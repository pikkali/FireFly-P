import spinal.core._
import spinal.lib._

import scala.language.postfixOps

/**
 * Fixed-point / integer Plasticity Engine evaluating the four-component synaptic update rule:
 *   w_{ji}(t+1) = w_{ji}(t) + A_{ji} * x_i * x_j + B_{ji} * x_j + C_{ji} * x_i + D_{ji}
 */
case class FixedPlasticityEngine(
  dataWidth: Int = 16,
  inputSize: Int = 1,
  outputSize: Int = 1
) extends Component {

  val io = new Bundle {
    val inputs = slave(Flow(TupleBundle(
      Vec(UInt(dataWidth bits), inputSize),              // xi
      Vec(UInt(dataWidth bits), outputSize * inputSize), // wji
      Vec(UInt(dataWidth bits), outputSize),             // xj
      Vec(UInt(dataWidth bits), outputSize * inputSize), // Aji
      Vec(UInt(dataWidth bits), outputSize * inputSize), // Bji
      Vec(UInt(dataWidth bits), outputSize * inputSize), // Cji
      Vec(UInt(dataWidth bits), outputSize * inputSize)  // Dji
    )))
    val outputs = master(Flow(Vec(UInt(dataWidth bits), outputSize * inputSize))) // wji + delta_wji
  }

  noIoPrefix()

  val (xi, wji, xj)        = (io.inputs._1, io.inputs._2, io.inputs._3)
  val (aji, bji, cji, dji) = (io.inputs._4, io.inputs._5, io.inputs._6, io.inputs._7)

  val A = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield (aji(o * inputSize + i) * xi(i) * xj(o)).resize(dataWidth)

  val B = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield (bji(o * inputSize + i) * xj(o)).resize(dataWidth)

  val C = for {
    o <- 0 until outputSize
    i <- 0 until inputSize
  } yield (cji(o * inputSize + i) * xi(i)).resize(dataWidth)

  val D = dji.map(_.resize(dataWidth))
  val W = wji.map(_.resize(dataWidth))

  io.outputs.valid   := io.inputs.valid
  io.outputs.payload := Vec(Seq(A, B, C, D, W).transpose.map(_.reduceBalancedTree(_ + _)))
}

object FixedPlasticityEngine {
  def main(args: Array[String]): Unit = {
    SpinalVerilog(FixedPlasticityEngine())
  }
}
