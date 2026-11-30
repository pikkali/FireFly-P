# [ISCAS'26] FireFly-P: FPGA-Accelerated Spiking Neural Network Plasticity for Robust Adaptive Control

[![IEEE ISCAS](https://img.shields.io/badge/IEEE%20ISCAS'26-10.1109%2FISCAS66217.2026.11561949-00629B.svg)](https://ieeexplore.ieee.org/document/11561949)
[![arXiv](https://img.shields.io/badge/arXiv-2601.21222-b31b1b.svg)](https://arxiv.org/abs/2601.21222)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)

**Authors:** Tenglong Li\*, Jindong Li\*, Guobin Shen, Dongcheng Zhao, Qian Zhang, Yi Zeng (\*Equal Contribution)  
**Venue:** *2026 IEEE International Symposium on Circuits and Systems (ISCAS)*, Shanghai, China, pp. 4157–4161, May 2026  
**Paper:** [IEEE Xplore (11561949)](https://ieeexplore.ieee.org/document/11561949) | [DOI](https://doi.org/10.1109/ISCAS66217.2026.11561949) | [arXiv (2601.21222)](https://arxiv.org/abs/2601.21222)

Official open-source **SpinalHDL** hardware implementation of **FireFly-P**, a compact dual-engine FPGA accelerator for **on-chip Spiking Neural Network (SNN) synaptic plasticity** targeting real-time adaptive robotic control on Xilinx Artix-7 FPGAs (Cmod A7-35T / `xc7a35tcpg236-3`).

> **Companion Offline Plasticity Training Framework:** [Plasticity-Driven Learning Framework (PDLF)](https://github.com/FloyedShen/Plasticity_Driven_Learning_Framework)  
> **Related FireFly Series Repositories:** [FireFly-T (TC'26)](https://github.com/pikkali/FireFly-T) · [FireFly-S (TCAS-I'25)](https://github.com/pikkali/FireFly-S) · [FireFly v2 (TCAD'24)](https://github.com/adamgallas/FireFly-v2) · [FireFly v1 (TVLSI'23)](https://github.com/adamgallas/FireFly-v1)

---

### Highlights & Architecture Overview

<p align="center">
  <img src="assets/architecture.png" width="100%" alt="FireFly-P Dual-Engine On-Chip Plasticity Architecture and Overlapping Pipeline"/>
</p>

- **Four-Component Learnable Synaptic Plasticity**: Computes the online update rule $\Delta w_{ij} = \alpha_{ij} S_j(t) S_i(t) + \beta_{ij} S_j(t) + \gamma_{ij} S_i(t) + \delta_{ij}$ with exponentially decaying spike traces $S(t) = \lambda S(t - 1) + s(t)$ entirely on chip without backpropagation.
- **Dual-Engine Computation Core** (`src/FireFly-P/source/engine/`): Pairs a psum-stationary **Forward Engine** (`FP16ForwardEngine`, `FixedForwardEngine`) with a parallel 4-term **Plasticity Engine** (`FP16PlasticityEngine`, `FixedPlasticityEngine`) that fetches packed $\{\alpha, \beta, \gamma, \delta\}$ parameters in a single wide memory beat.
- **Inter-Layer Overlapping Pipeline & Write-Priority Scheduler** (`src/FireFly-P/source/top/`): Overlaps Layer 1 synaptic updates with Layer 2 forward inference (and vice versa) over shared dual-port BRAMs using write-priority read/write arbitration (`AnyMemReadWriteSync`) and high-$F_{\max}$ credit counters (`CounterUpDownFMax`), avoiding double buffering and Read-After-Write hazards.
- **Ultra-Compact Edge Footprint**: Achieves **8 $\mu$s** end-to-end inference + plasticity update latency at 200 MHz on a Cmod A7-35T FPGA within **10.9k LUTs**, **47 DSPs**, and **0.713 W**.

### Hardware Implementation Results (Xilinx Cmod A7-35T, `xc7a35tcpg236-3`, 200 MHz)

#### Continuous Control Resource Breakdown (`27-128-8`, `P=(1, 4, 1)`, 0.713 W, 8 $\mu$s latency)

| Component | kLUTs | kREGs | BRAMs | DSPs |
| :--- | :---: | :---: | :---: | :---: |
| **L1 Forward Engine** | 2.9 (14.10%) | 3.5 (8.45%) | 2.0 (4.00%) | 12 (13.33%) |
| **L1 Plasticity Engine** | 3.1 (15.17%) | 4.8 (11.57%) | 0.0 (0.00%) | 16 (17.78%) |
| **L2 Forward Engine** | 1.6 (7.53%) | 2.2 (5.26%) | 0.5 (1.00%) | 3 (3.33%) |
| **L2 Plasticity Engine** | 3.2 (15.14%) | 4.8 (11.57%) | 0.0 (0.00%) | 16 (17.78%) |
| **Scheduler & Buffers** | 0.1 (0.88%) | 1.3 (3.15%) | 18.0 (36.00%) | 0 (0.00%) |
| **Total** | **10.9 (52.82%)** | **16.6 (40.00%)** | **20.5 (41.00%)** | **47 (52.22%)** |

<details>
<summary><b>Open-Source RTL Verification (Verilator 0-ULP Bit-Exact & Vivado 2024.2 Post-Route on Cmod A7-35T @ 200 MHz)</b></summary>

The open-source RTL has been verified **0-ULP bit-exact** in Verilator against IEEE-754 FP16 and fixed-point golden models, and implemented through full Post-Route P&R in Vivado 2024.2 (`xc7a35tcpg236-3`, 5.0 ns clock period):

| Metric | Paper (ISCAS'26 Table I) | Open-Source RTL (Vivado 2024.2 / Verilator) | Notes |
| :--- | :---: | :---: | :--- |
| **LUTs** | 10.9k (52.82%) | **10,488 (50.4%)** | Slightly lower LUT usage |
| **FFs / REGs** | 16.6k (40.00%) | **12,006 (28.9%)** | Cleaner pipelining & shared buffers |
| **BRAMs** | 20.5 (41.00%) | **19.0 (38.0%)** | Compact dual-port BRAM packing |
| **DSPs** | 47 (52.22%) | **51 (56.7%)** | +4 DSPs for explicit L1 FP16 MAC (`mul_fp16_d4`) |
| **Power (W)** | 0.713 W | **0.651 W** | Post-route vectorless estimate |
| **Timing (200 MHz)** | Met | **WNS = +0.216 ns** | 0 failing endpoints |
| **Step Latency** | 8 µs | **8.56 µs** (FP16) / **8.45 µs** (Fixed) | Includes 4-cycle L1 `mul_fp16_d4` pipeline |

</details>

#### MNIST On-Chip Learning Benchmark (`784-1024-10`, 200 MHz)

| Learning Rule | Network Topology | Accuracy | End-to-End FPS (Forward + Plasticity) | Frequency |
| :--- | :---: | :---: | :---: | :---: |
| Learnable 4-Term Plasticity (FireFly-P) | `784-1024-10` | **97.5%** | **32 FPS** | 200 MHz |

---

### Repository Structure

```text
FireFly-P/
├── assets/
│   └── architecture.png       # Dual-engine plasticity architecture diagram
├── build.sbt                  # SBT build definition (Scala 2.12.18, SpinalHDL 1.10.2a)
├── CITATION.cff               # Machine-readable citation metadata
├── project/
│   └── build.properties       # SBT version specification
├── scripts/
│   └── create_fp16_ips.tcl    # Vivado 2024.2 Tcl script generating the 5 Xilinx FP16 IPs
└── src/
    ├── FireFly-P/
    │   ├── source/
    │   │   ├── top/
    │   │   │   ├── FireFlyP.scala              # FP16 Dual-Engine Accelerator top-level & Verilog generator
    │   │   │   └── FixedFireFlyP.scala         # Fixed-point Dual-Engine Accelerator
    │   │   └── engine/
    │   │       ├── FP16ForwardEngine.scala     # FP16 LIF (tau_m=2) Forward Engine, spike gating & trace update
    │   │       ├── FP16PlasticityEngine.scala  # FP16 4-term Plasticity Engine
    │   │       ├── FixedForwardEngine.scala    # Fixed-point Forward Engine
    │   │       └── FixedPlasticityEngine.scala # Fixed-point 4-term Plasticity Engine
    │   └── sim/
    │       ├── FireFlyPSimRunner.scala         # Shared Verilator harness & IEEE-754 FP16 / fixed golden models
    │       ├── SimFireFlyP_Control_FP16.scala  # Continuous control (27-128-8) bit-exact IEEE-754 FP16 check
    │       ├── SimFireFlyP_Control_Fixed.scala # Continuous control (27-128-8) bit-exact fixed-point check
    │       └── SimFireFlyP_Mnist_Fixed.scala   # MNIST (784-1024-10) bit-exact fixed-point check
    └── Lib/
        └── source/
            ├── utils/         # AnyMemReadSync, AnyMemWriteSync, AnyMemReadWriteSync, UpCounter, CounterUpDownFMax, Utils
            └── xilinx/fp16/   # Xilinx Floating-Point v7.1 AXI4-Stream IP wrappers & cycle-accurate FP16 behavioral models
```

---

### Hardware Build, Simulation & Synthesis

#### Prerequisites

- JDK 17 (or JDK 11+)
- [sbt](https://www.scala-sbt.org/) 1.10.x
- [Verilator](https://verilator.org/) (for cycle-accurate RTL simulation)
- Xilinx Vivado 2024.2 (optional, for FPGA synthesis with Floating-Point v7.1 IP cores)

#### Compile RTL & Testbenches

```bash
sbt compile
sbt "Test / compile"
```

#### Run Cycle-Accurate RTL Simulations

All testbenches drive deterministic stimuli and plasticity parameters $\{\alpha, \beta, \gamma, \delta\}$ to verify 0-ULP IEEE-754 FP16 / fixed-point hardware equivalence across forward inference and online four-term synaptic updates (offline meta-training is provided in the companion [PDLF](https://github.com/FloyedShen/Plasticity_Driven_Learning_Framework) repository).

```bash
# Continuous control (27-128-8, P=(1,4,1)): bit-exact IEEE-754 FP16 LIF inference + 4-term online weight updates
sbt "Test / runMain SimFireFlyP_Control_FP16"

# Continuous control (27-128-8, P=(1,4,1)): bit-exact fixed-point verification
sbt "Test / runMain SimFireFlyP_Control_Fixed"

# MNIST online learning (784-1024-10, P=(4,4,1)): bit-exact fixed-point verification
sbt "Test / runMain SimFireFlyP_Mnist_Fixed"
```

Supported CLI flags: `--samples <N>`, `--seed <S>`, `--freq-mhz <M>`, `--wave`.

#### Generate Synthesizable Verilog & Xilinx FP16 IPs

```bash
# Generate FireFlyP.v (presets: control | compact | mnist)
sbt "runMain FireFlyP --preset control --target-dir generated"

# Generate the 5 Xilinx FP16 Floating-Point IP cores (acc_fp16_d8, add_fp16_d4, add_fp16_d11, mul_fp16_d4, mul_fp16_d6)
vivado -mode batch -source scripts/create_fp16_ips.tcl
```

---

### Citation

If you find this work useful in your research, please cite our paper:

```bibtex
@INPROCEEDINGS{11561949,
  author={Li, Tenglong and Li, Jindong and Shen, Guobin and Zhao, Dongcheng and Zhang, Qian and Zeng, Yi},
  booktitle={2026 IEEE International Symposium on Circuits and Systems (ISCAS)},
  title={FireFly-P: FPGA-Accelerated Spiking Neural Network Plasticity for Robust Adaptive Control},
  year={2026},
  pages={4157-4161},
  keywords={Spiking neural networks;Field programmable gate arrays;Synaptic plasticity;Adaptive control;On-chip learning;Hardware accelerator},
  doi={10.1109/ISCAS66217.2026.11561949}}
```

### License

This project is released under the [MIT License](LICENSE).
