import scala.util.Random

/** Shared deterministic RNG and IEEE-754 FP16 software reference utilities for FireFly-P. */
object Utils {

  def randomUBigInt(width: Int): BigInt =
    BigInt(width, Random)

  def randomUBigInt(rng: Random, width: Int): BigInt =
    BigInt(width, rng)

  /** Convert a Scala Float to IEEE-754 binary16 (FP16) bit pattern (flush subnormals to zero). */
  def floatToFp16(f: Float): Int = {
    val bits = java.lang.Float.floatToRawIntBits(f)
    val sign = (bits >>> 16) & 0x8000
    val exp  = ((bits >>> 23) & 0xFF) - 127 + 15
    val frac = bits & 0x7FFFFF
    if (exp <= 0) 0
    else if (exp >= 31) sign | 0x7C00
    else {
      val mant    = frac >>> 13
      val guard   = (frac >>> 12) & 1
      val sticky  = if ((frac & 0xFFF) != 0) 1 else 0
      val roundUp = if (guard == 1 && (sticky == 1 || (mant & 1) == 1)) 1 else 0
      val mSum    = mant + roundUp
      val eFinal  = exp + (mSum >>> 10)
      if (eFinal >= 31) sign | 0x7C00
      else sign | (eFinal << 10) | (mSum & 0x3FF)
    }
  }

  /** Convert an IEEE-754 binary16 bit pattern to a Scala Float (for display / debugging). */
  def fp16ToFloat(h: Int): Float = {
    val sign = (h & 0x8000) << 16
    val exp  = (h >>> 10) & 0x1F
    val frac = h & 0x3FF
    if (exp == 0) 0.0f
    else if (exp == 31) java.lang.Float.intBitsToFloat(sign | 0x7F800000 | (frac << 13))
    else java.lang.Float.intBitsToFloat(sign | ((exp - 15 + 127) << 23) | (frac << 13))
  }

  /** Exact multiplier-free FP16 halving (x / 2, FTZ), matching hardware LIF tau_m = 2 decay. */
  def fp16Half(x: Int): Int = {
    val h    = x & 0xFFFF
    val sign = h & 0x8000
    val exp  = (h >>> 10) & 0x1F
    val frac = h & 0x3FF
    if (exp <= 1) 0
    else if (exp == 31) h
    else sign | ((exp - 1) << 10) | frac
  }

  /** Exact IEEE-754 FP16 multiply (round-to-nearest-even, FTZ), bit-identical to FP16Behavioral.mul. */
  def fp16Mul(a: Int, b: Int): Int = {
    val ah = a & 0xFFFF
    val bh = b & 0xFFFF
    val sA = (ah >>> 15) & 1
    val eA = (ah >>> 10) & 0x1F
    val mA = 0x400 | (ah & 0x3FF)
    val sB = (bh >>> 15) & 1
    val eB = (bh >>> 10) & 0x1F
    val mB = 0x400 | (bh & 0x3FF)

    if (eA == 0 || eB == 0) return 0
    val sR      = (sA ^ sB) << 15
    val prod    = mA * mB
    val norm    = (prod >>> 21) & 1
    val mantRaw = if (norm == 1) (prod >>> 11) & 0x3FF else (prod >>> 10) & 0x3FF
    val guard   = if (norm == 1) (prod >>> 10) & 1 else (prod >>> 9) & 1
    val sticky  = if (norm == 1) (if ((prod & 0x3FF) != 0) 1 else 0) else (if ((prod & 0x1FF) != 0) 1 else 0)
    val roundUp = if (guard == 1 && (sticky == 1 || (mantRaw & 1) == 1)) 1 else 0
    val mantSum = mantRaw + roundUp
    val carry   = mantSum >>> 10
    val expRes  = eA + eB - 15 + norm + carry
    if (expRes <= 0) 0
    else if (expRes >= 31) sR | 0x7C00
    else sR | (expRes << 10) | (mantSum & 0x3FF)
  }

  /** Exact IEEE-754 FP16 add (round-to-nearest-even, FTZ), bit-identical to FP16Behavioral.add. */
  def fp16Add(a: Int, b: Int): Int = {
    val ah = a & 0xFFFF
    val bh = b & 0xFFFF
    val eA = (ah >>> 10) & 0x1F
    val eB = (bh >>> 10) & 0x1F
    if (eA == 0) return if (eB == 0) 0 else bh
    if (eB == 0) return ah

    val aGeB            = (ah & 0x7FFF) >= (bh & 0x7FFF)
    val (big, small)    = if (aGeB) (ah, bh) else (bh, ah)
    val sBig            = (big >>> 15) & 1
    val eBig            = (big >>> 10) & 0x1F
    val fBig            = big & 0x3FF
    val sSmall          = (small >>> 15) & 1
    val eSmall          = (small >>> 10) & 0x1F
    val fSmall          = small & 0x3FF

    val mBig   = (0x400 | fBig) << 3
    val mSmall = (0x400 | fSmall) << 3
    val diff   = eBig - eSmall

    val mSmallAligned =
      if (diff >= 14) 1
      else {
        val shifted = mSmall >>> diff
        val lost    = mSmall & ((1 << diff) - 1)
        if (lost != 0) shifted | 1 else shifted
      }

    val mag = if (sBig == sSmall) mBig + mSmallAligned else mBig - mSmallAligned
    if (mag == 0) return 0

    var normExp = eBig
    var normMag = mag
    if ((mag & 0x4000) != 0) {
      normExp = eBig + 1
      normMag = (mag >>> 1) | (mag & 1)
    } else {
      var lshift = 0
      while (lshift < 13 && ((normMag >>> (13 - lshift)) & 1) == 0) {
        lshift += 1
      }
      normExp = eBig - lshift
      normMag = (normMag << lshift) & 0x3FFF
    }

    val mantRaw = (normMag >>> 3) & 0x3FF
    val guard   = (normMag >>> 2) & 1
    val round   = (normMag >>> 1) & 1
    val sticky  = normMag & 1
    val roundUp = if (guard == 1 && (round == 1 || sticky == 1 || (mantRaw & 1) == 1)) 1 else 0
    val mantSum = mantRaw + roundUp
    val finalExp = normExp + (mantSum >>> 10)
    if (finalExp <= 0) 0
    else if (finalExp >= 31) (sBig << 15) | 0x7C00
    else (sBig << 15) | (finalExp << 10) | (mantSum & 0x3FF)
  }

  /** Generate a bounded random normal FP16 value in [-scale, +scale] for clean numerical tests. */
  def randomFp16(rng: Random, scale: Float = 0.5f): BigInt = {
    val v = (rng.nextFloat() * 2.0f - 1.0f) * scale
    BigInt(floatToFp16(v))
  }
}
