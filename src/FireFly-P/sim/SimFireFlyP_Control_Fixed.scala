/**
 * Bit-exact fixed-point verification of FixedFireFlyP on continuous control (27-128-8, T=4, P=(1,4,1)).
 */
object SimFireFlyP_Control_Fixed {
  def main(args: Array[String]): Unit = {
    FireFlyPSimRunner.runFixed(
      FireFlyPSimRunner.BenchmarkSpec(
        name           = "FireFlyP_Control_Fixed_27_128_8",
        inputSize      = 27,
        hiddenSize     = 128,
        outputSize     = 8,
        timeStep       = 4,
        lambda         = 4,
        dataWidth      = 16,
        parallel       = (1, 4, 1),
        defaultSamples = 4,
        freqMHz        = 200.0
      ),
      args
    )
  }
}
