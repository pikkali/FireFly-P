import spinal.core._
import spinal.lib._

import scala.language.postfixOps

/** Synchronous write helper for single and multi-bank SpinalHDL memories. */
object AnyMemWriteSync {
  def apply[T1 <: Data, T2 <: Data](mem: Mem[T1], wCmd: Stream[AddressValuePair[T2, T1]]): Unit = {
    wCmd.freeRun()
    mem.write(
      address = wCmd.address.asBits.asUInt.resized,
      data    = wCmd.value,
      enable  = wCmd.valid
    )
  }

  def apply[T1 <: Data, T2 <: Data](mem: Mem[T1], wCmd: Flow[AddressValuePair[T2, T1]]): Unit = {
    mem.write(
      address = wCmd.address.asBits.asUInt.resized,
      data    = wCmd.value,
      enable  = wCmd.valid
    )
  }
}
