package xilinx.fp16

import spinal.core._
import spinal.lib._

import scala.language.postfixOps

/** 8-cycle pipelined IEEE-754 FP16 accumulator (Xilinx Floating-Point v7.1 IP). */
object acc_fp16_d8 {
  val latency = 8
  val width   = 16

  class Ip extends FloatIpBlackBox(
    ipName       = "acc_fp16_d8",
    latency      = latency,
    numOfOperand = 1,
    inputWidth   = width,
    outputWidth  = width,
    isAcc        = true
  )

  def apply(a: Flow[Fragment[Bits]]): Flow[Fragment[Bits]] = new Composite(a, "acc") {
    val r = Flow(Fragment(Bits(width bits)))
    if (FloatSimConfig.verilatorSim) {
      val accReg  = RegInit(B(0, width bits))
      val isFirst = RegInit(True)
      val nextAcc = FP16Behavioral.add(Mux(isFirst, B(0, width bits), accReg), a.fragment)
      when(a.valid) {
        accReg  := nextAcc
        isFirst := a.last
      }
      r.valid    := Delay(a.valid, latency, init = False)
      r.last     := Delay(a.last, latency, init = False)
      r.fragment := Delay(nextAcc, latency)
    } else {
      val ip = new Ip()
      ip.io.accIn  << a
      ip.io.accOut >> r
    }
  }.r
}
