import spinal.core._
import spinal.lib._

/**
 * High-Fmax up/down credit counter with pre-computed +1/-1 paths
 * for tracking BRAM empty/full occupancy without adding critical-path mux depth.
 */
class CounterUpDownFMax(states: BigInt, init: BigInt) extends Area {
  val incr, decr = Bool()
  val value      = Reg(UInt(log2Up(states) bits)) init (init)
  val plusOne    = KeepAttribute(value + 1)
  val minusOne   = KeepAttribute(value - 1)
  when(incr =/= decr) {
    value := incr.mux(plusOne, minusOne)
  }
}
