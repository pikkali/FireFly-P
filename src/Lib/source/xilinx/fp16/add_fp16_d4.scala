package xilinx.fp16

import spinal.core._
import spinal.lib._

import scala.language.postfixOps

/** 4-cycle pipelined IEEE-754 FP16 adder (Xilinx Floating-Point v7.1 IP). */
object add_fp16_d4 {
  val latency = 4
  val width   = 16

  class Ip extends FloatIpBlackBox(
    ipName       = "add_fp16_d4",
    latency      = latency,
    numOfOperand = 2,
    inputWidth   = width,
    outputWidth  = width,
    isAcc        = false
  )

  def apply(a: Flow[Bits], b: Flow[Bits]): Flow[Bits] = new Composite(a, "add") {
    val r = Flow(Bits(width bits))
    if (FloatSimConfig.verilatorSim) {
      r.valid   := Delay(a.valid & b.valid, latency, init = False)
      r.payload := Delay(FP16Behavioral.add(a.payload, b.payload), latency)
    } else {
      val ip = new Ip()
      ip.io.a << a
      ip.io.b << b
      ip.io.r >> r
    }
  }.r
}
