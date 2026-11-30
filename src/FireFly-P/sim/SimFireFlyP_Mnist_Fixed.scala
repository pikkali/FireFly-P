/**
 * Bit-exact fixed-point verification of FixedFireFlyP on MNIST online learning (784-1024-10, T=4, P=(4,4,1)).
 */
object SimFireFlyP_Mnist_Fixed {
  def main(args: Array[String]): Unit = {
    FireFlyPSimRunner.runFixed(
      FireFlyPSimRunner.BenchmarkSpec(
        name           = "FireFlyP_Mnist_Fixed_784_1024_10",
        inputSize      = 784,
        hiddenSize     = 1024,
        outputSize     = 10,
        timeStep       = 4,
        lambda         = 4,
        dataWidth      = 16,
        parallel       = (4, 4, 1),
        defaultSamples = 2,
        freqMHz        = 200.0
      ),
      args
    )
  }
}
