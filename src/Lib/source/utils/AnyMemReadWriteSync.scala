import spinal.core._
import spinal.lib._

import scala.language.postfixOps

case class AddressValuePair[T1 <: Data, T2 <: Data](
  addressType: HardType[T1],
  valueType: HardType[T2]
) extends Bundle {
  val address = addressType()
  val value   = valueType()
}

/**
 * Write-priority synchronous read-write port wrapper for single-port / dual-port BRAMs.
 * Halts pending reads whenever a write command is valid to avoid Read-After-Write hazards.
 */
object AnyMemReadWriteSync {
  def apply[T1 <: Data, T2 <: Data](
    mem: Mem[T1],
    rCmd: Stream[T2],
    wCmd: Flow[AddressValuePair[T2, T1]]
  ): Stream[T1] = {
    val ret      = Stream(mem.wordType)
    val rCmdHalt = rCmd.haltWhen(wCmd.valid)
    val retValid = RegNextWhen(rCmdHalt.valid, rCmdHalt.ready, False)
    ret.payload := mem.readWriteSync(
      address     = wCmd.valid.mux(
        False -> rCmdHalt.payload.asBits.asUInt,
        True  -> wCmd.address.asBits.asUInt
      ).resized,
      data        = wCmd.value,
      enable      = rCmdHalt.ready | wCmd.valid,
      write       = wCmd.valid,
      duringWrite = dontRead
    )
    rCmdHalt.ready := ret.isFree
    ret.valid      := retValid
    ret
  }

  def apply[T1 <: Data, T2 <: Data, T3 <: Data](
    mem: Mem[T1],
    linkedData: T2,
    rCmd: Stream[T3],
    wCmd: Flow[AddressValuePair[T3, T1]]
  ): Stream[LinkedPort[T1, T2]] = {
    val ret       = Stream(LinkedPort(mem.wordType, linkedData))
    val rCmdHalt  = rCmd.haltWhen(wCmd.valid)
    val retValid  = RegNextWhen(rCmdHalt.valid, rCmdHalt.ready, False)
    val retLinked = RegNextWhen(linkedData, rCmdHalt.ready)
    ret.value := mem.readWriteSync(
      address     = wCmd.valid.mux(
        False -> rCmdHalt.payload.asBits.asUInt,
        True  -> wCmd.address.asBits.asUInt
      ).resized,
      data        = wCmd.value,
      enable      = rCmdHalt.ready | wCmd.valid,
      write       = wCmd.valid,
      duringWrite = dontRead
    )
    rCmdHalt.ready := ret.isFree
    ret.valid      := retValid
    ret.linked     := retLinked
    ret
  }
}
