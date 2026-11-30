import spinal.core._
import spinal.lib._
import xilinx.fp16._

import scala.language.postfixOps

/**
 * FP16 Forward Engine implementing the three-stage inference pipeline (FireFly-P, ISCAS 2026 Section III-B):
 *   1. Psum Calculation Unit: FP16 multiply-accumulate (Layer 1) or multiplier-free binary spike gating
 *      (Layer 2), reduced via a balanced FP16 adder tree and 8-cycle FP16 accumulator to obtain I(t).
 *   2. Neuron Dynamic Unit: multiplier-free LIF membrane update for tau_m = 2 via 5-bit exponent halving,
 *      V(t) = 0.5 * V(t - 1) + 0.5 * I(t), IEEE-754 threshold comparison s(t) = [V(t) >= V_th], and hard reset.
 *   3. Trace Update Unit: exponentially decaying spike trace S(t) = lambda * S(t - 1) + s(t).
 */
case class FP16ForwardEngine(
  dataWidth: Int = 16,
  lambdaBits: Int = 0x3800, // IEEE-754 FP16 0.5
  vThBits: Int = 0x3C00,    // IEEE-754 FP16 1.0
  spikeInput: Boolean = false,
  isOutputLayer: Boolean = false,
  inputSize: Int = 1,
  outputSize: Int = 1
) extends Component {

  assert(dataWidth == 16, "FP16ForwardEngine requires 16-bit IEEE-754 half-precision inputs")
  assert(isPow2(inputSize), "inputSize must be a power of 2 for balanced adder tree reduction")

  val io = new Bundle {
    val inputs = slave(Stream(Fragment(TupleBundle(
      Vec(Bits(dataWidth bits), inputSize),              // input (FP16 state or 1-bit spike in LSB)
      Vec(Bits(dataWidth bits), outputSize * inputSize), // synaptic weight (FP16)
      Vec(Bits(dataWidth bits), outputSize),             // previous membrane potential V(t - 1)
      Vec(Bits(dataWidth bits), outputSize)              // previous spike trace S(t - 1)
    ))))
    val outputs = master(Stream(TupleBundle(
      Vec(Bits(dataWidth bits), outputSize),             // post-reset membrane potential V(t)
      Vec(Bits(dataWidth bits), outputSize),             // updated spike trace S(t)
      Vec(Bool(), outputSize)                            // binary spike s(t)
    )))
  }

  noIoPrefix()

  // Stage 1: input-weight product (FP16 mul for continuous inputs; multiplier-free MUX for binary spikes)
  val iMulw = for (l <- 0 until outputSize * inputSize) yield {
    if (spikeInput) {
      val gated = Flow(Bits(dataWidth bits))
      val spk   = io.inputs._1(l % inputSize)(0)
      gated.valid   := Delay(io.inputs.fire, 4, init = False)
      gated.payload := Delay(Mux(spk, io.inputs._2(l), B(0, dataWidth bits)), 4)
      gated
    } else {
      val inputFlow, weightFlow = Flow(Bits(dataWidth bits))
      Seq(inputFlow, weightFlow).foreach(_.valid := io.inputs.fire)
      inputFlow.payload  := io.inputs._1(l % inputSize)
      weightFlow.payload := io.inputs._2(l)
      mul_fp16_d4(inputFlow, weightFlow)
    }
  }

  // Balanced FP16 adder tree across input parallelism (latency = 4 + 4 * log2(inputSize))
  val adderTree = for (o <- 0 until outputSize) yield {
    iMulw
      .slice(o * inputSize, o * inputSize + inputSize)
      .reduceBalancedTree((x, y) => add_fp16_d4(x, y))
  }

  val treeLatency = 4 + 4 * log2Up(inputSize)

  // Accumulate synaptic input current I(t) across input tiles (latency = treeLatency + 8)
  val accIn = Vec(Flow(Fragment(Bits(dataWidth bits))), outputSize)
  for (o <- 0 until outputSize) {
    accIn(o).valid    := adderTree(o).valid
    accIn(o).fragment := adderTree(o).payload
    accIn(o).last     := Delay(io.inputs.lastFire, treeLatency, init = False)
  }
  val acc = accIn.map(x => acc_fp16_d8(x))

  // Buffer prior V(t-1) per burst so multi-beat and stalled tiles align cleanly with acc.last
  val prevVFifo = StreamFifo(Vec(Bits(dataWidth bits), outputSize), depth = 8)
  prevVFifo.io.push.valid   := io.inputs.firstFire
  prevVFifo.io.push.payload := io.inputs._3
  prevVFifo.io.pop.ready    := acc.head.valid & acc.head.last

  // Stage 2: Neuron Dynamic Unit — V(t) = 0.5 * V(t - 1) + 0.5 * I(t) (tau_m = 2, latency + 4)
  val vNew = for (o <- 0 until outputSize) yield {
    val halfVFlow, halfIFlow = Flow(Bits(dataWidth bits))
    val fireAcc              = acc.head.valid & acc.head.last
    halfVFlow.valid   := fireAcc
    halfVFlow.payload := FP16Behavioral.half(prevVFifo.io.pop.payload(o))
    halfIFlow.valid   := fireAcc
    halfIFlow.payload := FP16Behavioral.half(acc(o).fragment)
    add_fp16_d4(halfVFlow, halfIFlow)
  }

  // Threshold comparison s(t) = [V(t) >= V_th] and hard reset on spike (combinational, 0 DSPs)
  val vThMag = U(vThBits & 0x7FFF, 15 bits)
  val spikes = Vec(Bool(), outputSize)
  val vPostReset = Vec(Bits(dataWidth bits), outputSize)
  for (o <- 0 until outputSize) {
    val vBits = vNew(o).payload
    val fired =
      if (isOutputLayer) False
      else (!vBits.msb && (vBits(14 downto 0).asUInt >= vThMag))
    spikes(o)     := fired
    vPostReset(o) := Mux(fired, B(0, dataWidth bits), vBits)
  }

  // Stage 3: Trace Update Unit — S(t) = lambda * S(t - 1) + s(t) (latency = treeLatency + 16)
  val tMull = for (o <- 0 until outputSize) yield {
    val tFlow, lFlow = Flow(Bits(dataWidth bits))
    tFlow.valid   := io.inputs.firstFire
    tFlow.payload := io.inputs._4(o)
    lFlow.valid   := io.inputs.firstFire
    lFlow.payload := B(lambdaBits, dataWidth bits)
    mul_fp16_d6(tFlow, lFlow)
  }

  val traceMulFifo = StreamFifo(Vec(Bits(dataWidth bits), outputSize), depth = 8)
  traceMulFifo.io.push.valid   := tMull.head.valid
  traceMulFifo.io.push.payload := Vec(tMull.map(_.payload))
  traceMulFifo.io.pop.ready    := vNew.head.valid

  val traceNew = for (o <- 0 until outputSize) yield {
    val spkFlow, decFlow = Flow(Bits(dataWidth bits))
    Seq(spkFlow, decFlow).foreach(_.valid := vNew.head.valid)
    spkFlow.payload := Mux(spikes(o), B(0x3C00, dataWidth bits), B(0x0000, dataWidth bits))
    decFlow.payload := traceMulFifo.io.pop.payload(o)
    add_fp16_d4(spkFlow, decFlow)
  }

  // Output skid FIFO absorbing full in-flight pipeline depth under downstream backpressure
  val pipeDepth = treeLatency + 16
  val fifoDepth = 1 << log2Up(pipeDepth + 4)
  val outFifo = StreamFifo(
    TupleBundle3(
      Vec(Bits(dataWidth bits), outputSize),
      Vec(Bits(dataWidth bits), outputSize),
      Vec(Bool(), outputSize)
    ),
    depth = fifoDepth
  )
  outFifo.io.push.valid := traceNew.head.valid
  outFifo.io.push._1    := Delay(vPostReset, 4)
  outFifo.io.push._2    := Vec(traceNew.map(_.payload))
  outFifo.io.push._3    := Delay(spikes, 4)

  io.inputs.ready   := (outFifo.io.availability >= pipeDepth) && prevVFifo.io.push.ready
  io.outputs.valid  := outFifo.io.pop.valid
  io.outputs._1     := outFifo.io.pop._1
  io.outputs._2     := outFifo.io.pop._2
  io.outputs._3     := outFifo.io.pop._3
  outFifo.io.pop.ready := io.outputs.ready
}

object FP16ForwardEngine {
  def main(args: Array[String]): Unit = {
    SpinalVerilog(FP16ForwardEngine())
  }
}
