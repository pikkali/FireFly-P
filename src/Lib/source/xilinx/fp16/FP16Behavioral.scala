package xilinx.fp16

import spinal.core._
import spinal.lib._

import scala.language.postfixOps

/**
 * Pure SpinalHDL IEEE-754 binary16 (FP16) arithmetic primitives:
 *   - `half`: synthesizable multiplier-free halving (x / 2 via 5-bit exponent decrement)
 *             used directly in RTL for LIF membrane decay with tau_m = 2.
 *   - `mul`, `add`, `acc`: exact round-to-nearest-even (FTZ) behavioral models used in
 *             Verilator simulation when `FloatSimConfig.verilatorSim = true`.
 */
object FP16Behavioral {

  /** Multiplier-free FP16 halving (x / 2, FTZ) via 5-bit exponent decrement. */
  def half(x: Bits): Bits = {
    val sign = x(15)
    val exp  = x(14 downto 10).asUInt
    val frac = x(9 downto 0)
    val res  = Bits(16 bits)
    when(exp <= 1) {
      res := B(0, 16 bits)
    } elsewhen (exp === 31) {
      res := x
    } otherwise {
      res := sign ## (exp - 1).asBits ## frac
    }
    res
  }

  /** Combinational IEEE-754 FP16 multiplier (round-to-nearest-even, FTZ). */
  def mul(a: Bits, b: Bits): Bits = {
    val sA     = a(15)
    val eA     = a(14 downto 10).asUInt
    val mA     = U"1" @@ a(9 downto 0).asUInt
    val sB     = b(15)
    val eB     = b(14 downto 10).asUInt
    val mB     = U"1" @@ b(9 downto 0).asUInt
    val isZero = (eA === 0) || (eB === 0)

    val sR      = sA ^ sB
    val prod    = mA * mB
    val norm    = prod(21)
    val mantRaw = Mux(norm, prod(20 downto 11), prod(19 downto 10))
    val guard   = Mux(norm, prod(10), prod(9))
    val sticky  = Mux(norm, prod(9 downto 0).orR, prod(8 downto 0).orR)
    val roundUp = guard && (sticky || mantRaw(0))
    val mantSum = mantRaw.resize(11) + roundUp.asUInt.resize(11)
    val carry   = mantSum(10)

    val expRes =
      eA.resize(7).asSInt + eB.resize(7).asSInt - S(15, 7 bits) +
        norm.asUInt.resize(7).asSInt + carry.asUInt.resize(7).asSInt

    val res = Bits(16 bits)
    when(isZero || expRes <= 0) {
      res := B(0, 16 bits)
    } elsewhen (expRes >= 31) {
      res := sR ## B"5'x1F" ## B(0, 10 bits)
    } otherwise {
      res := sR ## expRes(4 downto 0).asBits ## mantSum(9 downto 0).asBits
    }
    res
  }

  /** Combinational IEEE-754 FP16 adder (round-to-nearest-even, FTZ). */
  def add(a: Bits, b: Bits): Bits = {
    val eA = a(14 downto 10).asUInt
    val eB = b(14 downto 10).asUInt

    val aGeB  = a(14 downto 0).asUInt >= b(14 downto 0).asUInt
    val big   = Mux(aGeB, a, b)
    val small = Mux(aGeB, b, a)

    val sBig   = big(15)
    val eBig   = big(14 downto 10).asUInt
    val fBig   = big(9 downto 0).asUInt
    val sSmall = small(15)
    val eSmall = small(14 downto 10).asUInt
    val fSmall = small(9 downto 0).asUInt

    val mBig   = (U"1" @@ fBig @@ U"3'd0")   // 14 bits: [13]=1, [12:3]=frac, [2:0]=GRS
    val mSmall = (U"1" @@ fSmall @@ U"3'd0") // 14 bits
    val diff   = eBig - eSmall               // 5 bits, 0..30

    val mSmallAligned = UInt(14 bits)
    when(diff >= 14) {
      mSmallAligned := U(1, 14 bits)
    } otherwise {
      val sh       = diff(3 downto 0)
      val shifted  = mSmall |>> sh
      val lostMask = (U(1, 14 bits) |<< sh) - 1
      val stickyIn = (mSmall & lostMask).orR
      mSmallAligned := shifted | stickyIn.asUInt.resize(14)
    }

    val mag = Mux(sBig === sSmall, mBig.resize(15) + mSmallAligned.resize(15), mBig.resize(15) - mSmallAligned.resize(15))

    val lshift = UInt(4 bits)
    lshift := U(13, 4 bits)
    for (k <- 13 to 0 by -1) {
      when(mag(13 - k)) {
        lshift := U(k, 4 bits)
      }
    }

    val normExp = SInt(7 bits)
    val normMag = UInt(14 bits)
    when(mag(14)) {
      normExp := eBig.resize(7).asSInt + 1
      normMag := (mag >> 1).resize(14) | mag(0).asUInt.resize(14)
    } otherwise {
      normExp := eBig.resize(7).asSInt - lshift.resize(7).asSInt
      normMag := (mag(13 downto 0) |<< lshift).resize(14)
    }

    val mantRaw  = normMag(12 downto 3)
    val guard    = normMag(2)
    val round    = normMag(1)
    val sticky   = normMag(0)
    val roundUp  = guard && (round || sticky || mantRaw(0))
    val mantSum  = mantRaw.resize(11) + roundUp.asUInt.resize(11)
    val finalExp = normExp + mantSum(10).asUInt.resize(7).asSInt

    val res = Bits(16 bits)
    when(eA === 0) {
      res := Mux(eB === 0, B(0, 16 bits), b)
    } elsewhen (eB === 0) {
      res := a
    } elsewhen (mag === 0 || finalExp <= 0) {
      res := B(0, 16 bits)
    } elsewhen (finalExp >= 31) {
      res := sBig ## B"5'x1F" ## B(0, 10 bits)
    } otherwise {
      res := sBig ## finalExp(4 downto 0).asBits ## mantSum(9 downto 0).asBits
    }
    res
  }
}
