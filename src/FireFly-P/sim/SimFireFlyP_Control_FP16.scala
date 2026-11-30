/**
 * Bit-exact IEEE-754 FP16 verification of FireFly-P on continuous control (27-128-8, T=4, P=(1,4,1)).
 * Verifies LIF inference (tau_m=2), binary spike gating, spike-trace decay, and 4-term online plasticity.
 */
object SimFireFlyP_Control_FP16 {
  def main(args: Array[String]): Unit = {
    FireFlyPSimRunner.runFP16(
      FireFlyPSimRunner.BenchmarkSpec(
        name           = "FireFlyP_Control_FP16_27_128_8",
        inputSize      = 27,
        hiddenSize     = 128,
        outputSize     = 8,
        timeStep       = 4,
        lambdaBits     = 0x3800, // FP16 0.5
        vThBits        = 0x3800, // FP16 0.5
        dataWidth      = 16,
        parallel       = (1, 4, 1),
        defaultSamples = 4,
        freqMHz        = 200.0
      ),
      args
    )
  }
}
