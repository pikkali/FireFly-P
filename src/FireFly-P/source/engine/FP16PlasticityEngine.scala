import spinal.core._
import spinal.lib._
import xilinx.fp16._

import scala.language.postfixOps

/**
 * FP16 Plasticity Engine computing the four-component parametric synaptic update rule in parallel:
 *   w_{ji}(t+1) = w_{ji}(t) + alpha_{ji} * S_i(t) * S_j(t) + beta_{ji} * S_j(t) + gamma_{ji} * S_i(t) + delta_{ji}
 * Total pipeline latency = 16 cycles.
 */
case class FP16PlasticityEngine(
  dataWidth: Int = 16,
  inputSize: Int = 1,
  outputSize: Int = 1
) extends Component {

  assert(isPow2(inputSize))

  val io = new Bundle {
    val inputs = slave(Flow(TupleBundle(
      Vec(Bits(dataWidth bits), inputSize),              // pre-synaptic trace xi
      Vec(Bits(dataWidth bits), outputSize * inputSize), // current weight wji
      Vec(Bits(dataWidth bits), outputSize),             // post-synaptic trace xj
      Vec(Bits(dataWidth bits), outputSize * inputSize), // associative coeff alpha (Aji)
      Vec(Bits(dataWidth bits), outputSize * inputSize), // post-synaptic coeff beta (Bji)
      Vec(Bits(dataWidth bits), outputSize * inputSize), // pre-synaptic coeff gamma (Cji)
      Vec(Bits(dataWidth bits), outputSize * inputSize)  // decay coeff delta (Dji)
    )))
    val outputs = master(Flow(Vec(Bits(dataWidth bits), outputSize * inputSize))) // wji + delta_wji
  }

  noIoPrefix()

  val (xi, wji, xj)        = (io.inputs._1, io.inputs._2, io.inputs._3)
  val (aji, bji, cji, dji) = (io.inputs._4, io.inputs._5, io.inputs._6, io.inputs._7)

  // Associative term: Aji * (xi * xj) (latency = 8 cycles; delay Aji by 4 cycles to align with xi * xj)
  val A = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield {
    val xiFlow, xjFlow, ajiFlow = Flow(Bits(dataWidth bits))
    Seq(xiFlow, xjFlow).foreach(_.valid := io.inputs.valid)
    xiFlow.payload  := xi(i)
    xjFlow.payload  := xj(o)
    ajiFlow.valid   := Delay(io.inputs.valid, 4, init = False)
    ajiFlow.payload := Delay(aji(o * inputSize + i), 4)
    mul_fp16_d4(ajiFlow, mul_fp16_d4(xiFlow, xjFlow))
  }

  // Post-synaptic term: Bji * xj (latency = 4 cycles)
  val B = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield {
    val xjFlow, bjiFlow = Flow(Bits(dataWidth bits))
    Seq(xjFlow, bjiFlow).foreach(_.valid := io.inputs.valid)
    xjFlow.payload  := xj(o)
    bjiFlow.payload := bji(o * inputSize + i)
    mul_fp16_d4(bjiFlow, xjFlow)
  }

  // Pre-synaptic term: Cji * xi (latency = 4 cycles)
  val C = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield {
    val xiFlow, cjiFlow = Flow(Bits(dataWidth bits))
    Seq(xiFlow, cjiFlow).foreach(_.valid := io.inputs.valid)
    xiFlow.payload  := xi(i)
    cjiFlow.payload := cji(o * inputSize + i)
    mul_fp16_d4(cjiFlow, xiFlow)
  }

  // B + C (latency = 8 cycles, aligned with A)
  val BC = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield {
    val bFlow, cFlow = Flow(Bits(dataWidth bits))
    Seq(bFlow, cFlow).foreach(_.valid := B(o * inputSize + i).valid)
    bFlow.payload := B(o * inputSize + i).payload
    cFlow.payload := C(o * inputSize + i).payload
    add_fp16_d4(bFlow, cFlow)
  }

  // A + B + C (latency = 12 cycles)
  val ABC = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield {
    val aFlow, bcFlow = Flow(Bits(dataWidth bits))
    Seq(aFlow, bcFlow).foreach(_.valid := A(o * inputSize + i).valid)
    aFlow.payload  := A(o * inputSize + i).payload
    bcFlow.payload := BC(o * inputSize + i).payload
    add_fp16_d4(aFlow, bcFlow)
  }

  // D + W (latency = 11 + 1 = 12 cycles, aligned with ABC)
  val DW = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield {
    val djiFlow, wjiFlow = Flow(Bits(dataWidth bits))
    Seq(djiFlow, wjiFlow).foreach(_.valid := io.inputs.valid)
    djiFlow.payload := dji(o * inputSize + i)
    wjiFlow.payload := wji(o * inputSize + i)
    RegNext(add_fp16_d11(djiFlow, wjiFlow))
  }

  // Final updated weight: (A + B + C) + (D + W) (latency = 16 cycles)
  val ABCDW = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield {
    val abcFlow, dwFlow = Flow(Bits(dataWidth bits))
    Seq(abcFlow, dwFlow).foreach(_.valid := ABC(o * inputSize + i).valid)
    abcFlow.payload := ABC(o * inputSize + i).payload
    dwFlow.payload  := DW(o * inputSize + i).payload
    add_fp16_d4(abcFlow, dwFlow)
  }

  io.outputs.valid   := ABCDW.head.valid
  io.outputs.payload := Vec(ABCDW.map(_.payload))
}

object FP16PlasticityEngine {
  def main(args: Array[String]): Unit = {
    SpinalVerilog(FP16PlasticityEngine())
  }
}
