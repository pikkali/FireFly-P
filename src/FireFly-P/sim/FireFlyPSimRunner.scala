import spinal.core._
import spinal.core.sim._
import spinal.lib._
import spinal.lib.sim._

import scala.collection.mutable.ArrayBuffer
import scala.language.postfixOps
import scala.util.Random

/**
 * Shared Verilator simulation harness for FireFly-P (ISCAS 2026).
 *
 * Supports:
 *   1. Bit-exact IEEE-754 FP16 verification of [[FireFlyP]] (forward LIF inference, spike-gated Layer 2,
 *      spike-trace decay, and 4-term online synaptic plasticity) using cycle-accurate behavioral FP16 models.
 *   2. Bit-exact integer verification of [[FixedFireFlyP]] across multi-sample continuous control and MNIST workloads.
 */
object FireFlyPSimRunner {

  case class BenchmarkSpec(
    name: String,
    inputSize: Int,
    hiddenSize: Int,
    outputSize: Int,
    timeStep: Int = 4,
    lambda: Int = 4,
    lambdaBits: Int = 0x3800, // IEEE-754 FP16 0.5
    vThBits: Int = 0x3C00,    // IEEE-754 FP16 1.0
    dataWidth: Int = 16,
    parallel: (Int, Int, Int) = (1, 4, 1),
    defaultSamples: Int = 4,
    freqMHz: Double = 200.0
  )

  case class CliOptions(
    samples: Int,
    seed: Int = 0,
    freqMHz: Double = 200.0,
    wave: Boolean = false
  )

  def parseArgs(args: Array[String], spec: BenchmarkSpec): CliOptions = {
    var samples = spec.defaultSamples
    var seed    = 0
    var freqMHz = spec.freqMHz
    var wave    = false

    var i = 0
    while (i < args.length) {
      args(i) match {
        case "--samples" if i + 1 < args.length  => samples = args(i + 1).toInt; i += 2
        case "--seed" if i + 1 < args.length     => seed = args(i + 1).toInt; i += 2
        case "--freq-mhz" if i + 1 < args.length => freqMHz = args(i + 1).toDouble; i += 2
        case "--wave"                            => wave = true; i += 1
        case other =>
          throw new IllegalArgumentException(s"Unknown argument: $other")
      }
    }
    CliOptions(samples = samples, seed = seed, freqMHz = freqMHz, wave = wave)
  }

  private def packWeights(
    w1: Array[Array[BigInt]],
    w2: Array[Array[BigInt]],
    p1: Int,
    p2: Int,
    p3: Int
  ): (Seq[Seq[BigInt]], Seq[Seq[BigInt]]) = (
    w1.toVector.map(_.toVector.grouped(p1).toVector).grouped(p2).toVector.flatMap(_.transpose.map(_.flatten)),
    w2.toVector.map(_.toVector.grouped(p2).toVector).grouped(p3).toVector.flatMap(_.transpose.map(_.flatten))
  )

  private def packParams(
    p1Arr: Seq[Seq[(BigInt, BigInt, BigInt, BigInt)]],
    p2Arr: Seq[Seq[(BigInt, BigInt, BigInt, BigInt)]],
    p1: Int,
    p2: Int,
    p3: Int
  ): (Seq[Seq[(BigInt, BigInt, BigInt, BigInt)]], Seq[Seq[(BigInt, BigInt, BigInt, BigInt)]]) = (
    p1Arr.toVector.map(_.toVector.grouped(p1).toVector).grouped(p2).toVector.flatMap(_.transpose.map(_.flatten)),
    p2Arr.toVector.map(_.toVector.grouped(p2).toVector).grouped(p3).toVector.flatMap(_.transpose.map(_.flatten))
  )

  private def reduceBalancedFp16(xs: Seq[Int]): Int = {
    if (xs.length == 1) xs.head
    else reduceBalancedFp16(
      xs.grouped(2).map(g => if (g.length == 2) Utils.fp16Add(g(0), g(1)) else g(0)).toSeq
    )
  }

  private def fp16PlasticityUpdate(
    xi: Int,
    wji: Int,
    xj: Int,
    aji: Int,
    bji: Int,
    cji: Int,
    dji: Int
  ): Int = {
    val a     = Utils.fp16Mul(aji, Utils.fp16Mul(xi, xj))
    val b     = Utils.fp16Mul(bji, xj)
    val c     = Utils.fp16Mul(cji, xi)
    val bc    = Utils.fp16Add(b, c)
    val abc   = Utils.fp16Add(a, bc)
    val dw    = Utils.fp16Add(dji, wji)
    Utils.fp16Add(abc, dw)
  }

  /**
   * Runs cycle-accurate, bit-exact IEEE-754 FP16 verification of [[FireFlyP]]
   * (LIF inference with tau_m=2, binary spike gating, trace decay, and 4-term online weight updates).
   */
  def runFP16(spec: BenchmarkSpec, args: Array[String]): Unit = {
    val opts         = parseArgs(args, spec)
    val rng          = new Random(opts.seed)
    val (p1, p2, p3) = spec.parallel
    val inputTile    = spec.inputSize / p1
    val hiddenTile   = spec.hiddenSize / p2
    val outputTile   = spec.outputSize / p3
    val simLength    = opts.samples

    val inputs = Seq.fill(simLength, spec.timeStep, spec.inputSize)(Utils.randomFp16(rng, 1.0f))
    val weight = (
      Array.fill(spec.hiddenSize, spec.inputSize)(Utils.randomFp16(rng, 0.5f)),
      Array.fill(spec.outputSize, spec.hiddenSize)(Utils.randomFp16(rng, 0.25f))
    )
    val param = (
      Seq.fill(spec.hiddenSize, spec.inputSize)((
        Utils.randomFp16(rng, 0.05f),
        Utils.randomFp16(rng, 0.05f),
        Utils.randomFp16(rng, 0.05f),
        Utils.randomFp16(rng, 0.01f)
      )),
      Seq.fill(spec.outputSize, spec.hiddenSize)((
        Utils.randomFp16(rng, 0.05f),
        Utils.randomFp16(rng, 0.05f),
        Utils.randomFp16(rng, 0.05f),
        Utils.randomFp16(rng, 0.01f)
      ))
    )

    val initWeight = packWeights(weight._1, weight._2, p1, p2, p3)
    val initParam  = packParams(param._1, param._2, p1, p2, p3)

    // Bit-exact IEEE-754 FP16 golden reference matching hardware tree and pipeline reduction order
    val refBeats = ArrayBuffer[Seq[BigInt]]()
    var totalSpikes = 0
    var totalHidden = 0

    for (l <- 0 until simLength) {
      val v1     = Array.fill(spec.hiddenSize)(0)
      val trace1 = Array.fill(spec.hiddenSize)(0)
      val v2     = Array.fill(spec.outputSize)(0)

      for (t <- 0 until spec.timeStep) {
        val spikes1 = Array.fill(spec.hiddenSize)(false)

        // Layer 1 forward (FP16 MAC + LIF tau_m=2 + threshold + hard reset + trace update)
        for (h <- 0 until spec.hiddenSize) {
          var acc = 0
          for (tile <- 0 until inputTile) {
            val prods = (0 until p1).map { j =>
              val idx = tile * p1 + j
              Utils.fp16Mul(inputs(l)(t)(idx).toInt, weight._1(h)(idx).toInt)
            }
            acc = Utils.fp16Add(acc, reduceBalancedFp16(prods))
          }
          val vNew  = Utils.fp16Add(Utils.fp16Half(v1(h)), Utils.fp16Half(acc))
          val fired = ((vNew & 0x8000) == 0) && ((vNew & 0x7FFF) >= (spec.vThBits & 0x7FFF))
          spikes1(h) = fired
          if (fired) totalSpikes += 1
          totalHidden += 1
          v1(h) = if (fired) 0 else vNew
          trace1(h) = Utils.fp16Add(
            if (fired) 0x3C00 else 0,
            Utils.fp16Mul(trace1(h), spec.lambdaBits)
          )

          // Layer 1 online 4-term FP16 synaptic plasticity update
          for (i <- 0 until spec.inputSize) {
            val (a, b, c, d) = param._1(h)(i)
            val wNext = fp16PlasticityUpdate(
              xi  = inputs(l)(t)(i).toInt,
              wji = weight._1(h)(i).toInt,
              xj  = trace1(h),
              aji = a.toInt,
              bji = b.toInt,
              cji = c.toInt,
              dji = d.toInt
            )
            weight._1(h)(i) = BigInt(wNext)
          }
        }

        // Layer 2 forward (multiplier-free spike gating + leaky continuous readout)
        for (o <- 0 until spec.outputSize) {
          var acc = 0
          for (tile <- 0 until hiddenTile) {
            val gated = (0 until p2).map { j =>
              val idx = tile * p2 + j
              if (spikes1(idx)) weight._2(o)(idx).toInt else 0
            }
            acc = Utils.fp16Add(acc, reduceBalancedFp16(gated))
          }
          v2(o) = Utils.fp16Add(Utils.fp16Half(v2(o)), Utils.fp16Half(acc))

          // Layer 2 online 4-term FP16 synaptic plasticity update
          for (h <- 0 until spec.hiddenSize) {
            val (a, b, c, d) = param._2(o)(h)
            val wNext = fp16PlasticityUpdate(
              xi  = trace1(h),
              wji = weight._2(o)(h).toInt,
              xj  = v2(o),
              aji = a.toInt,
              bji = b.toInt,
              cji = c.toInt,
              dji = d.toInt
            )
            weight._2(o)(h) = BigInt(wNext)
          }
        }

        for (o <- 0 until outputTile) {
          refBeats += v2.slice(o * p3, (o + 1) * p3).map(BigInt(_)).toSeq
        }
      }
    }

    val fireRatePct = 100.0 * totalSpikes / scala.math.max(1, totalHidden)
    println(
      f"[${spec.name}] FP16 bit-exact check | topology=${spec.inputSize}-${spec.hiddenSize}-${spec.outputSize} " +
        f"T=${spec.timeStep} parallel=${spec.parallel} samples=$simLength " +
        f"L1FireRate=$fireRatePct%.1f%% refBeats=${refBeats.size}"
    )

    xilinx.fp16.FloatSimConfig.verilatorSim = true
    try {
      val simCfg = if (opts.wave) SimConfig.withFstWave.allOptimisation else SimConfig.allOptimisation
      val compiled = simCfg.compile(
        rtl = FireFlyP(
          dataWidth  = spec.dataWidth,
          inputSize  = spec.inputSize,
          hiddenSize = spec.hiddenSize,
          outputSize = spec.outputSize,
          timeStep   = spec.timeStep,
          lambdaBits = spec.lambdaBits,
          vThBits    = spec.vThBits,
          parallel   = spec.parallel,
          initWeight = initWeight,
          initParam  = initParam
        )
      )

      compiled.doSim(seed = opts.seed) { dut =>
        dut.clockDomain.forkStimulus(period = 10)
        SimTimeout(1000000000L)

        val scoreBoard = ScoreboardInOrder[Seq[BigInt]]()
        refBeats.foreach(scoreBoard.pushRef)

        var simInputL, simInputT, simInputI = 0
        StreamMonitor(dut.io.inputs, dut.clockDomain) { _ =>
          if (simInputL < simLength) {
            simInputI += 1
            if (simInputI >= inputTile) {
              simInputI = 0
              simInputT += 1
              if (simInputT >= spec.timeStep) {
                simInputT = 0
                simInputL += 1
              }
            }
          }
        }

        StreamDriver(dut.io.inputs, dut.clockDomain) { payload =>
          if (simInputL < simLength) {
            val inputSlice = inputs(simInputL)(simInputT).slice(simInputI * p1, (simInputI + 1) * p1)
            (payload, inputSlice).zipped.foreach(_ #= _)
          } else {
            payload.randomize()
          }
          simInputL < simLength
        }.setFactor(1.0f)

        FlowMonitor(dut.io.outputs, dut.clockDomain) { payload =>
          scoreBoard.pushDut(payload.map(_.toBigInt).toSeq)
        }

        dut.clockDomain.waitActiveEdgeWhere(scoreBoard.ref.isEmpty)
        val totalCycles     = simTime() / 10L
        val cyclesPerStep   = totalCycles.toDouble / (simLength * spec.timeStep)
        val cyclesPerSample = totalCycles.toDouble / simLength
        val stepLatencyUs   = cyclesPerStep / opts.freqMHz
        val sampleLatencyUs = cyclesPerSample / opts.freqMHz

        println("==================================================")
        println(s"FP16 Simulation PASSED (bit-exact IEEE-754): ${spec.name}")
        println(s"  totalCycles        : $totalCycles (samples = $simLength, T = ${spec.timeStep})")
        println(f"  cycles / timestep  : $cyclesPerStep%.1f ($stepLatencyUs%.2f us @ ${opts.freqMHz}%.0f MHz)")
        println(f"  cycles / sample    : $cyclesPerSample%.1f ($sampleLatencyUs%.2f us @ ${opts.freqMHz}%.0f MHz)")
        println("==================================================")
      }
    } finally {
      xilinx.fp16.FloatSimConfig.verilatorSim = false
    }
  }

  /** Runs cycle-accurate, bit-exact verification of [[FixedFireFlyP]] (inference + online plasticity). */
  def runFixed(spec: BenchmarkSpec, args: Array[String]): Unit = {
    val opts         = parseArgs(args, spec)
    val rng          = new Random(opts.seed)
    val (p1, p2, p3) = spec.parallel
    val inputTile    = spec.inputSize / p1
    val outputTile   = spec.outputSize / p3
    val mask         = (BigInt(1) << spec.dataWidth) - 1
    val simLength    = opts.samples

    val inputs = Seq.fill(simLength, spec.timeStep, spec.inputSize)(
      Utils.randomUBigInt(rng, spec.dataWidth)
    )
    val weight = (
      Array.fill(spec.hiddenSize, spec.inputSize)(Utils.randomUBigInt(rng, spec.dataWidth)),
      Array.fill(spec.outputSize, spec.hiddenSize)(Utils.randomUBigInt(rng, spec.dataWidth))
    )
    val param = (
      Seq.fill(spec.hiddenSize, spec.inputSize)((
        Utils.randomUBigInt(rng, spec.dataWidth),
        Utils.randomUBigInt(rng, spec.dataWidth),
        Utils.randomUBigInt(rng, spec.dataWidth),
        Utils.randomUBigInt(rng, spec.dataWidth)
      )),
      Seq.fill(spec.outputSize, spec.hiddenSize)((
        Utils.randomUBigInt(rng, spec.dataWidth),
        Utils.randomUBigInt(rng, spec.dataWidth),
        Utils.randomUBigInt(rng, spec.dataWidth),
        Utils.randomUBigInt(rng, spec.dataWidth)
      ))
    )

    val initWeight = packWeights(weight._1, weight._2, p1, p2, p3)
    val initParam  = packParams(param._1, param._2, p1, p2, p3)

    val psum = (
      Array.fill(simLength, spec.timeStep + 1, spec.hiddenSize)(BigInt(0)),
      Array.fill(simLength, spec.timeStep + 1, spec.outputSize)(BigInt(0))
    )
    val trace    = Array.fill(simLength, spec.timeStep + 1, spec.hiddenSize)(BigInt(0))
    val refBeats = ArrayBuffer[Seq[BigInt]]()

    for (l <- 0 until simLength) {
      for (t <- 0 until spec.timeStep) {
        val dot1 = weight._1.map(w => (w, inputs(l)(t)).zipped.map(_ * _).sum)
        for (h <- 0 until spec.hiddenSize) {
          psum._1(l)(t + 1)(h) = (psum._1(l)(t)(h) + dot1(h)) & mask
          val spike1 = if (psum._1(l)(t + 1)(h) > 0) 1 else 0
          trace(l)(t + 1)(h) = (spec.lambda * trace(l)(t)(h) + spike1) & mask
          for (i <- 0 until spec.inputSize) {
            val (aji, bji, cji, dji) = param._1(h)(i)
            val (xi, xj)             = (inputs(l)(t)(i), trace(l)(t + 1)(h))
            weight._1(h)(i) = (weight._1(h)(i) + aji * xi * xj + bji * xj + cji * xi + dji) & mask
          }
        }

        val dot2 = weight._2.map(w =>
          (w, psum._1(l)(t + 1)).zipped.map((x, y) => if (y > 0) x else BigInt(0)).sum
        )
        for (o <- 0 until spec.outputSize) {
          psum._2(l)(t + 1)(o) = (psum._2(l)(t)(o) + dot2(o)) & mask
          for (h <- 0 until spec.hiddenSize) {
            val (aji, bji, cji, dji) = param._2(o)(h)
            val (xi, xj)             = (trace(l)(t + 1)(h), psum._2(l)(t + 1)(o))
            weight._2(o)(h) = (weight._2(o)(h) + aji * xi * xj + bji * xj + cji * xi + dji) & mask
          }
        }

        for (o <- 0 until outputTile) {
          refBeats += psum._2(l)(t + 1).slice(o * p3, (o + 1) * p3).toSeq
        }
      }
    }

    println(
      s"[${spec.name}] topology=${spec.inputSize}-${spec.hiddenSize}-${spec.outputSize} " +
        s"T=${spec.timeStep} parallel=${spec.parallel} samples=$simLength refBeats=${refBeats.size}"
    )

    val simCfg = if (opts.wave) SimConfig.withFstWave.allOptimisation else SimConfig.allOptimisation
    val compiled = simCfg.compile(
      rtl = FixedFireFlyP(
        dataWidth  = spec.dataWidth,
        inputSize  = spec.inputSize,
        hiddenSize = spec.hiddenSize,
        outputSize = spec.outputSize,
        timeStep   = spec.timeStep,
        lambda     = spec.lambda,
        parallel   = spec.parallel,
        initWeight = initWeight,
        initParam  = initParam
      )
    )

    compiled.doSim(seed = opts.seed) { dut =>
      dut.clockDomain.forkStimulus(period = 10)
      SimTimeout(1000000000L)

      val scoreBoard = ScoreboardInOrder[Seq[BigInt]]()
      refBeats.foreach(scoreBoard.pushRef)

      var simInputL, simInputT, simInputI = 0
      StreamMonitor(dut.io.inputs, dut.clockDomain) { _ =>
        if (simInputL < simLength) {
          simInputI += 1
          if (simInputI >= inputTile) {
            simInputI = 0
            simInputT += 1
            if (simInputT >= spec.timeStep) {
              simInputT = 0
              simInputL += 1
            }
          }
        }
      }

      StreamDriver(dut.io.inputs, dut.clockDomain) { payload =>
        if (simInputL < simLength) {
          val inputSlice = inputs(simInputL)(simInputT).slice(simInputI * p1, (simInputI + 1) * p1)
          (payload, inputSlice).zipped.foreach(_ #= _)
        } else {
          payload.randomize()
        }
        simInputL < simLength
      }.setFactor(1.0f)

      FlowMonitor(dut.io.outputs, dut.clockDomain) { payload =>
        scoreBoard.pushDut(payload.map(_.toBigInt).toSeq)
      }

      dut.clockDomain.waitActiveEdgeWhere(scoreBoard.ref.isEmpty)
      val totalCycles     = simTime() / 10L
      val cyclesPerStep   = totalCycles.toDouble / (simLength * spec.timeStep)
      val cyclesPerSample = totalCycles.toDouble / simLength
      val latencyUs       = cyclesPerSample / opts.freqMHz
      val stepLatencyUs   = cyclesPerStep / opts.freqMHz
      val fps             = (opts.freqMHz * 1e6) / cyclesPerSample

      println("==================================================")
      println(s"Fixed Simulation PASSED (bit-exact): ${spec.name}")
      println(s"  totalCycles        : $totalCycles (samples = $simLength, T = ${spec.timeStep})")
      println(f"  cycles / timestep  : $cyclesPerStep%.1f ($stepLatencyUs%.2f us @ ${opts.freqMHz}%.0f MHz)")
      println(f"  cycles / sample    : $cyclesPerSample%.1f ($latencyUs%.2f us @ ${opts.freqMHz}%.0f MHz)")
      println(f"  throughput         : $fps%.2f FPS @ ${opts.freqMHz}%.0f MHz")
      println("==================================================")
    }
  }
}
