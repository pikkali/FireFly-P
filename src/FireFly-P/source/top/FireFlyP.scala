import spinal.core._
import spinal.lib._

import scala.language.postfixOps
import scala.util.Random

/**
 * FireFly-P: FP16 Dual-Engine SNN Plasticity Accelerator (ISCAS 2026).
 *
 * Integrates two pipelined layers, each pairing an FP16ForwardEngine (inference + trace update)
 * with an FP16PlasticityEngine (4-term online synaptic weight update) over shared dual-port
 * on-chip BRAMs coordinated by a write-priority credit scheduler.
 */
case class FireFlyP(
  dataWidth: Int = 16,
  inputSize: Int = 27,
  hiddenSize: Int = 128,
  outputSize: Int = 8,
  timeStep: Int = 4,
  lambdaBits: Int = 0x3800,
  vThBits: Int = 0x3C00,
  parallel: (Int, Int, Int) = (1, 4, 1),
  initWeight: (Seq[Seq[BigInt]], Seq[Seq[BigInt]]),
  initParam: (
    Seq[Seq[(BigInt, BigInt, BigInt, BigInt)]],
    Seq[Seq[(BigInt, BigInt, BigInt, BigInt)]]
  )
) extends Component {

  val inputTile  = inputSize / parallel._1
  val hiddenTile = hiddenSize / parallel._2
  val outputTile = outputSize / parallel._3
  assert(inputSize % parallel._1 == 0)
  assert(hiddenSize % parallel._2 == 0)
  assert(outputSize % parallel._3 == 0)

  val io = new Bundle {
    val inputs  = slave(Stream(Vec(Bits(dataWidth bits), parallel._1)))
    val outputs = master(Flow(Vec(Bits(dataWidth bits), parallel._3)))
  }

  noIoPrefix()

  val layer1 = new Area {
    val input = new Area {
      val ram   = Mem(Seq.fill(inputTile)(Vec(B(0, dataWidth bits), parallel._1)))
      val state = RegInit(False) // False: forward pass, True: plasticity update

      // Port 1: Read for layer1.forward or layer1.plasticity
      val read = new Area {
        val cmd       = Stream(ram.addressType)
        val addr      = UpCounter(inputTile, cmd.fire)
        val iter      = UpCounter(hiddenTile, addr.willOverflow)
        val firstIter = RegNextWhen(iter.willOverflowIfEna, iter.willEnable, True)
        val lastIter  = iter.willOverflowIfEna

        val data = AnyMemReadSync(ram, TupleBundle(state, addr.willOverflowIfEna, lastIter), cmd)
        cmd.payload := addr.value

        when(iter.willOverflow) {
          state := !state
        }
      }

      // Port 2: Write from io.inputs
      val write = new Area {
        val cmd  = Flow(AddressValuePair(ram.addressType, ram.wordType))
        val addr = UpCounter(inputTile, cmd.fire)

        cmd.valid   := io.inputs.fire
        cmd.address := addr.value
        cmd.value   := io.inputs.payload
        AnyMemWriteSync(ram, cmd)

        val nEmpty, nFull = Bool()
        val depth         = inputTile
        val emptyTracker = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) - 1) {
          incr   := cmd.fire
          decr   := read.cmd.fire & !state & read.firstIter
          nEmpty := value.msb
        }
        val fullTracker = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) + depth - 1) {
          incr  := read.data.fire & read.data.linked._1 & read.data.linked._3
          decr  := cmd.fire
          nFull := value.msb
        }

        io.inputs.ready := !state & nFull
        read.cmd.valid  := state | (nEmpty | !read.firstIter)
      }
    }

    val weight = new Area {
      // Layout: (hiddenTile * inputTile, parallel._2 * parallel._1)
      val ram   = Mem(initWeight._1.map(x => Vec(x.map(B(_, dataWidth bits)))))
      val state = RegInit(False) // False: forward pass, True: plasticity update

      // Port 1: Read for layer1.forward or layer1.plasticity
      val read = new Area {
        val cmd  = Stream(ram.addressType)
        val addr = UpCounter(hiddenTile * inputTile, cmd.fire)
        val data = AnyMemReadSync(ram, cmd)

        cmd.payload := addr.value

        when(addr.willOverflow) {
          state := !state
        }
      }

      // Port 2: Write updated weights from layer1.plasticity
      val write = new Area {
        val cmd  = Flow(AddressValuePair(ram.addressType, ram.wordType))
        val addr = UpCounter(hiddenTile * inputTile, cmd.fire)
        AnyMemWriteSync(ram, cmd)

        cmd.address := addr.value

        val nEmpty = Bool()
        val depth  = hiddenTile * inputTile
        val emptyTracker = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) + depth - 1) {
          incr   := cmd.fire
          decr   := read.cmd.fire & !state
          nEmpty := value.msb
        }

        read.cmd.valid := state | nEmpty
      }
    }

    val param = new Area {
      // Packed plasticity coefficients {alpha, beta, gamma, delta} per synapse
      val rom = Mem(initParam._1.map(x =>
        Vec(x.map(y => TupleBundle(
          B(y._1, dataWidth bits), B(y._2, dataWidth bits),
          B(y._3, dataWidth bits), B(y._4, dataWidth bits)
        )))
      ))

      val read = new Area {
        val cmd  = Stream(rom.addressType)
        val addr = UpCounter(hiddenTile * inputTile, cmd.fire)
        val data = AnyMemReadSync(rom, cmd)

        cmd.payload := addr.value
        cmd.valid   := True
      }
    }

    val psum = new Area {
      val ram = Mem(Seq.fill(hiddenTile)(Vec(B(0, dataWidth bits), parallel._2)))

      val read = new Area {
        val cmd  = Stream(ram.addressType)
        val addr = UpCounter(hiddenTile, cmd.fire)
        val data = AnyMemReadSync(ram, cmd)
        cmd.payload := addr.value
      }

      val write = new Area {
        val cmd  = Flow(AddressValuePair(ram.addressType, ram.wordType))
        val addr = UpCounter(hiddenTile, cmd.fire)
        val step = UpCounter(timeStep, addr.willOverflow)
        val last = step.willOverflowIfEna

        cmd.address := addr.value
        AnyMemWriteSync(ram, cmd)

        val nEmpty = Bool()
        val depth  = hiddenTile
        val emptyTracker = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) + depth - 1) {
          incr   := cmd.fire
          decr   := read.cmd.fire
          nEmpty := value.msb
        }

        read.cmd.valid := nEmpty
      }
    }

    val trace = new Area {
      val ram   = Mem(Seq.fill(hiddenTile)(Vec(B(0, dataWidth bits), parallel._2)))
      val state = RegInit(False) // False: forward pass, True: plasticity update

      // Port 1: Read for layer1.forward or layer1.plasticity
      val read = new Area {
        val cmd         = Stream(ram.addressType)
        val addr        = UpCounter(hiddenTile, cmd.fire)
        val forwardStep = UpCounter(timeStep, addr.willOverflow & !state)
        val data        = AnyMemReadSync(ram, forwardStep.value === 0, cmd)

        cmd.payload := addr.value

        when(addr.willOverflow) {
          state := !state
        }
      }

      // Port 2: Shared write-priority port for layer1.forward writes and layer2.plasticity reads
      val readwrite = new Area {
        val rCmd      = Stream(ram.addressType)
        val wCmd      = Flow(AddressValuePair(ram.addressType, ram.wordType))
        val rAddr     = UpCounter(hiddenTile, rCmd.fire)
        val wAddr     = UpCounter(hiddenTile, wCmd.fire)
        val iter      = UpCounter(outputTile, rAddr.willOverflow)
        val firstIter = RegNextWhen(iter.willOverflowIfEna, iter.willEnable, True)

        rCmd.payload := rAddr.value
        wCmd.address := wAddr.value
        val data = AnyMemReadWriteSync(
          ram,
          TupleBundle(rAddr.willOverflowIfEna, iter.willOverflowIfEna),
          rCmd,
          wCmd
        )

        val nEmptyP0, nEmptyP1, nFull = Bool()
        val depth                     = hiddenTile
        val emptyTrackerP0 = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) + depth - 1) {
          incr     := wCmd.fire
          decr     := read.cmd.fire & !state
          nEmptyP0 := value.msb
        }
        val emptyTrackerP1 = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) - 1) {
          incr     := wCmd.fire
          decr     := rCmd.fire & firstIter
          nEmptyP1 := value.msb
        }
        val fullTracker = new CounterUpDownFMax(1 << (log2Up(depth) + 1), 1 << log2Up(depth)) {
          incr  := wCmd.fire
          decr  := data.fire & data.linked._2
          nFull := value.msb
        }

        read.cmd.valid := !state | nEmptyP0
        rCmd.valid     := nEmptyP1 | !firstIter
      }
    }

    val forward = new Area {
      val engine = FP16ForwardEngine(
        dataWidth     = dataWidth,
        lambdaBits    = lambdaBits,
        vThBits       = vThBits,
        spikeInput    = false,
        isOutputLayer = false,
        inputSize     = parallel._1,
        outputSize    = parallel._2
      )
      val inputs = cloneOf(engine.io.inputs)
      val state  = input.read.data.linked._1
      inputs.valid := !state & input.read.data.valid & weight.read.data.valid &
        (!inputs.first | (psum.read.data.valid & trace.read.data.valid))
      inputs._1   := input.read.data.value
      inputs._2   := weight.read.data.payload
      inputs._3   := psum.read.data.payload
      inputs._4   := Mux(trace.read.data.linked, cloneOf(inputs._4).getZero, trace.read.data.value)
      inputs.last := input.read.data.linked._2
      psum.read.data.ready := !state & input.read.data.valid &
        weight.read.data.valid & inputs.first & trace.read.data.valid & inputs.ready

      inputs >-> engine.io.inputs

      psum.write.cmd.valid := engine.io.outputs.fire
      psum.write.cmd.value := Mux(
        psum.write.last,
        cloneOf(engine.io.outputs._1).getZero,
        engine.io.outputs._1
      )

      trace.readwrite.wCmd.valid := engine.io.outputs.fire
      trace.readwrite.wCmd.value := engine.io.outputs._2
    }

    val plasticity = new Area {
      val engine = FP16PlasticityEngine(dataWidth, parallel._1, parallel._2)
      val inputs = cloneOf(engine.io.inputs)
      val state  = input.read.data.linked._1
      inputs.valid := state & input.read.data.valid &
        weight.read.data.valid & trace.read.data.valid & param.read.data.valid
      inputs._1 := input.read.data.value                  // xi
      inputs._2 := weight.read.data.payload               // wji
      inputs._3 := trace.read.data.value                  // xj
      inputs._4 := Vec(param.read.data.payload.map(_._1)) // Aji
      inputs._5 := Vec(param.read.data.payload.map(_._2)) // Bji
      inputs._6 := Vec(param.read.data.payload.map(_._3)) // Cji
      inputs._7 := Vec(param.read.data.payload.map(_._4)) // Dji

      Seq(input.read.data.ready, weight.read.data.ready)
        .foreach(_ := Mux(state, inputs.fire, forward.inputs.fire))
      trace.read.data.ready := Mux(
        state,
        inputs.fire & input.read.data.linked._2,
        forward.inputs.firstFire
      )
      param.read.data.ready := inputs.fire & state

      inputs >-> engine.io.inputs
      weight.write.cmd.valid := engine.io.outputs.valid
      weight.write.cmd.value := engine.io.outputs.payload
    }
  }

  val layer2 = new Area {
    val input = new Area {
      val ram = Mem(Seq.fill(hiddenTile)(Vec(B(0, 1 bits), parallel._2)))

      val read = new Area {
        val cmd       = Stream(ram.addressType)
        val addr      = UpCounter(hiddenTile, cmd.fire)
        val iter      = UpCounter(outputTile, addr.willOverflow)
        val firstIter = RegNextWhen(iter.willOverflowIfEna, iter.willEnable, True)
        val lastIter  = iter.willOverflowIfEna

        val data = AnyMemReadSync(ram, TupleBundle(addr.willOverflowIfEna, lastIter), cmd)
        cmd.payload := addr.value
      }

      val write = new Area {
        val cmd  = Flow(AddressValuePair(ram.addressType, ram.wordType))
        val addr = UpCounter(hiddenTile, cmd.fire)

        cmd.valid   := layer1.forward.engine.io.outputs.fire
        cmd.address := addr.value
        cmd.value   := Vec(layer1.forward.engine.io.outputs._3.map(_.asBits))
        AnyMemWriteSync(ram, cmd)

        val nEmpty, nFull = Bool()
        val depth         = hiddenTile
        val emptyTracker = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) - 1) {
          incr   := cmd.fire
          decr   := read.cmd.fire & read.firstIter
          nEmpty := value.msb
        }
        val fullTracker = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) + depth - 1) {
          incr  := read.data.fire & read.data.linked._2
          decr  := cmd.fire
          nFull := value.msb
        }

        layer1.forward.engine.io.outputs.ready := nFull & layer1.trace.readwrite.nFull
        read.cmd.valid                         := nEmpty | !read.firstIter
      }
    }

    val weight = new Area {
      // Layout: (outputTile * hiddenTile, parallel._3 * parallel._2)
      val ram   = Mem(initWeight._2.map(x => Vec(x.map(B(_, dataWidth bits)))))
      val state = RegInit(False) // False: forward pass, True: plasticity update

      val read = new Area {
        val cmd  = Stream(ram.addressType)
        val addr = UpCounter(outputTile * hiddenTile, cmd.fire)
        val data = AnyMemReadSync(ram, state, cmd)

        cmd.payload := addr.value

        when(addr.willOverflow) {
          state := !state
        }
      }

      val write = new Area {
        val cmd  = Flow(AddressValuePair(ram.addressType, ram.wordType))
        val addr = UpCounter(outputTile * hiddenTile, cmd.fire)
        AnyMemWriteSync(ram, cmd)

        cmd.address := addr.value

        val nEmpty = Bool()
        val depth  = outputTile * hiddenTile
        val emptyTracker = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) + depth - 1) {
          incr   := cmd.fire
          decr   := read.cmd.fire & !state
          nEmpty := value.msb
        }

        read.cmd.valid := state | nEmpty
      }
    }

    val param = new Area {
      val rom = Mem(initParam._2.map(x =>
        Vec(x.map(y => TupleBundle(
          B(y._1, dataWidth bits), B(y._2, dataWidth bits),
          B(y._3, dataWidth bits), B(y._4, dataWidth bits)
        )))
      ))

      val read = new Area {
        val cmd  = Stream(rom.addressType)
        val addr = UpCounter(outputTile * hiddenTile, cmd.fire)
        val data = AnyMemReadSync(rom, cmd)

        cmd.payload := addr.value
        cmd.valid   := True
      }
    }

    val psum = new Area {
      val ram   = Mem(Seq.fill(outputTile)(Vec(B(0, dataWidth bits), parallel._3)))
      val state = RegInit(False)

      val read = new Area {
        val cmd         = Stream(ram.addressType)
        val addr        = UpCounter(outputTile, cmd.fire)
        val forwardStep = UpCounter(timeStep, addr.willOverflow & !state)
        val data        = AnyMemReadSync(ram, forwardStep.value === 0, cmd)

        cmd.payload := addr.value

        when(addr.willOverflow) {
          state := !state
        }
      }

      val write = new Area {
        val cmd  = Flow(AddressValuePair(ram.addressType, ram.wordType))
        val addr = UpCounter(outputTile, cmd.fire)

        cmd.address := addr.value
        AnyMemWriteSync(ram, cmd)

        val nEmpty = Bool()
        val depth  = outputTile
        val emptyTracker = new CounterUpDownFMax(1 << (log2Up(depth) + 1), (1 << log2Up(depth)) + depth - 1) {
          incr   := cmd.fire
          decr   := read.cmd.fire & !state
          nEmpty := value.msb
        }

        read.cmd.valid := !state | nEmpty
      }
    }

    val forward = new Area {
      val engine = FP16ForwardEngine(
        dataWidth     = dataWidth,
        lambdaBits    = lambdaBits,
        vThBits       = vThBits,
        spikeInput    = true,
        isOutputLayer = true,
        inputSize     = parallel._2,
        outputSize    = parallel._3
      )
      val inputs = cloneOf(engine.io.inputs)
      val state  = weight.read.data.linked
      inputs.valid := !state & input.read.data.valid &
        weight.read.data.valid & (!inputs.first | psum.read.data.valid)
      inputs._1   := input.read.data.value.resized
      inputs._2   := weight.read.data.value
      inputs._3   := Mux(psum.read.data.linked, cloneOf(inputs._3).getZero, psum.read.data.value)
      inputs._4   := cloneOf(inputs._4).getZero
      inputs.last := input.read.data.linked._1

      inputs >-> engine.io.inputs

      input.read.data.ready := inputs.fire
      psum.write.cmd.valid  := engine.io.outputs.fire
      psum.write.cmd.value  := engine.io.outputs._1

      io.outputs.valid   := engine.io.outputs.fire
      io.outputs.payload := engine.io.outputs._1
      engine.io.outputs.freeRun()
    }

    val plasticity = new Area {
      val engine = FP16PlasticityEngine(dataWidth, parallel._2, parallel._3)
      val inputs = cloneOf(engine.io.inputs)
      val state  = weight.read.data.linked
      inputs.valid := state & layer1.trace.readwrite.data.valid &
        weight.read.data.valid & psum.read.data.valid & param.read.data.valid
      inputs._1 := layer1.trace.readwrite.data.value      // xi
      inputs._2 := weight.read.data.value                 // wji
      inputs._3 := psum.read.data.value                   // xj
      inputs._4 := Vec(param.read.data.payload.map(_._1)) // Aji
      inputs._5 := Vec(param.read.data.payload.map(_._2)) // Bji
      inputs._6 := Vec(param.read.data.payload.map(_._3)) // Cji
      inputs._7 := Vec(param.read.data.payload.map(_._4)) // Dji

      weight.read.data.ready            := Mux(state, inputs.fire, forward.inputs.fire)
      layer1.trace.readwrite.data.ready := inputs.fire
      psum.read.data.ready := Mux(
        state,
        inputs.fire & layer1.trace.readwrite.data.linked._1,
        forward.inputs.firstFire
      )
      param.read.data.ready := inputs.fire & state

      inputs >-> engine.io.inputs
      weight.write.cmd.valid := engine.io.outputs.valid
      weight.write.cmd.value := engine.io.outputs.payload
    }
  }
}

object FireFlyP {
  /**
   * Generate synthesizable Verilog for FireFly-P (FP16 Dual-Engine Accelerator).
   *
   * Supported CLI flags:
   *   --preset <control|compact|mnist>   Network preset (default: control = 27-128-8, P=(1,4,1))
   *   --target-dir <dir>                 Output Verilog directory (default: generated)
   *   --seed <int>                       RNG seed for memory initialization (default: 0)
   */
  def main(args: Array[String]): Unit = {
    var preset    = "control"
    var targetDir = "generated"
    var seed      = 0

    var i = 0
    while (i < args.length) {
      args(i) match {
        case "--preset" if i + 1 < args.length     => preset = args(i + 1); i += 2
        case "--target-dir" if i + 1 < args.length => targetDir = args(i + 1); i += 2
        case "--seed" if i + 1 < args.length       => seed = args(i + 1).toInt; i += 2
        case other =>
          throw new IllegalArgumentException(s"Unknown argument: $other")
      }
    }

    val (inSize, hidSize, outSize, par) = preset.toLowerCase match {
      case "control" => (27, 128, 8, (1, 4, 1))
      case "compact" => (3, 128, 1, (1, 4, 1))
      case "mnist"   => (784, 1024, 10, (4, 4, 1))
      case other     => throw new IllegalArgumentException(s"Unknown preset: $other")
    }

    val rng       = new Random(seed)
    val dataWidth = 16
    val (p1, p2, p3) = par
    val initWeight = (
      Seq.fill((hidSize / p2) * (inSize / p1), p2 * p1)(Utils.randomFp16(rng, 0.25f)),
      Seq.fill((outSize / p3) * (hidSize / p2), p3 * p2)(Utils.randomFp16(rng, 0.25f))
    )
    val initParam = (
      Seq.fill((hidSize / p2) * (inSize / p1), p2 * p1)(
        (
          Utils.randomFp16(rng, 0.05f),
          Utils.randomFp16(rng, 0.05f),
          Utils.randomFp16(rng, 0.05f),
          Utils.randomFp16(rng, 0.01f)
        )
      ),
      Seq.fill((outSize / p3) * (hidSize / p2), p3 * p2)(
        (
          Utils.randomFp16(rng, 0.05f),
          Utils.randomFp16(rng, 0.05f),
          Utils.randomFp16(rng, 0.05f),
          Utils.randomFp16(rng, 0.01f)
        )
      )
    )

    xilinx.fp16.FloatSimConfig.verilatorSim = false
    SpinalConfig(targetDirectory = targetDir).generateVerilog(
      FireFlyP(
        dataWidth  = dataWidth,
        inputSize  = inSize,
        hiddenSize = hidSize,
        outputSize = outSize,
        timeStep   = 4,
        lambdaBits = 0x3800,
        vThBits    = 0x3C00,
        parallel   = par,
        initWeight = initWeight,
        initParam  = initParam
      )
    )
  }
}
