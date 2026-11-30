import spinal.core._
import spinal.lib._

import scala.language.postfixOps

/**
 * Fixed-point / integer Forward Engine for bit-exact Verilator simulation and low-precision studies.
 * Performs psum-stationary accumulation across input tiles and updates the per-neuron spike trace.
 */
case class FixedForwardEngine(
  dataWidth: Int = 16,
  lambda: Int = 4,
  inputSize: Int = 1,
  outputSize: Int = 1
) extends Component {

  val io = new Bundle {
    val inputs = slave(Stream(Fragment(TupleBundle(
      Vec(UInt(dataWidth bits), inputSize),              // input
      Vec(UInt(dataWidth bits), outputSize * inputSize), // weight
      Vec(UInt(dataWidth bits), outputSize),             // psum
      Vec(UInt(dataWidth bits), outputSize)              // trace
    ))))
    val outputs = master(Stream(TupleBundle(
      Vec(UInt(dataWidth bits), outputSize),             // updated psum
      Vec(UInt(dataWidth bits), outputSize)              // updated trace
    )))
  }

  noIoPrefix()

  val outputs = cloneOf(io.outputs)

  val iMulw   = Vec(Vec(UInt(dataWidth bits), inputSize), outputSize)
  val psumReg = Vec(RegInit(U(0, dataWidth bits)), outputSize)
  val psumNext = Vec(
    (Mux(io.inputs.first, io.inputs._3, psumReg), iMulw).zipped
      .map((p, m) => (m :+ p).reduceBalancedTree(_ + _))
  )
  val traceReg = RegNextWhen(io.inputs._4, io.inputs.firstFire, cloneOf(io.inputs._4).getZero)
  val traceNext = Vec(
    (Mux(io.inputs.first, io.inputs._4, traceReg), psumNext).zipped
      .map((x, y) => (x * U(lambda) + (y > 0).asUInt).resize(dataWidth))
  )

  for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } {
    iMulw(o)(i) := (io.inputs._1(i) * io.inputs._2(o * inputSize + i)).resize(dataWidth)
  }

  when(io.inputs.fire) {
    psumReg := psumNext
  }

  outputs.valid   := io.inputs.valid & io.inputs.last
  outputs._1      := psumNext
  outputs._2      := traceNext
  outputs >-> io.outputs
  io.inputs.ready := outputs.ready | !io.inputs.last
}

object FixedForwardEngine {
  def main(args: Array[String]): Unit = {
    SpinalVerilog(FixedForwardEngine())
  }
}
