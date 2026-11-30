# ==============================================================================
# FireFly-P: Vivado 2024.2 Floating-Point IP Generation Script
# Target FPGA: Xilinx Artix-7 Cmod A7-35T (xc7a35tcpg236-3) @ 200 MHz
#
# Usage (inside an open Vivado project or batch mode):
#   vivado -mode batch -source scripts/create_fp16_ips.tcl
# ==============================================================================

set target_part "xc7a35tcpg236-3"
set proj_name   "FireFlyP_vivado"
set proj_dir    "./vivado_project"

if {[current_project -quiet] eq ""} {
    create_project $proj_name $proj_dir -part $target_part -force
}

# 1. FP16 Accumulator (latency = 8, non-blocking, TLAST pass-through)
create_ip -name floating_point -vendor xilinx.com -library ip -version 7.1 -module_name acc_fp16_d8
set_property -dict [list \
    CONFIG.Operation_Type           {Accumulator} \
    CONFIG.Add_Sub_Value            {Add} \
    CONFIG.A_Precision_Type         {Half} \
    CONFIG.C_A_Exponent_Width       {5} \
    CONFIG.C_A_Fraction_Width       {11} \
    CONFIG.Result_Precision_Type    {Half} \
    CONFIG.C_Result_Exponent_Width  {5} \
    CONFIG.C_Result_Fraction_Width  {11} \
    CONFIG.C_Accum_Msb              {32} \
    CONFIG.C_Accum_Lsb              {-24} \
    CONFIG.C_Accum_Input_Msb        {15} \
    CONFIG.C_Mult_Usage             {Medium_Usage} \
    CONFIG.Flow_Control             {NonBlocking} \
    CONFIG.Has_RESULT_TREADY        {false} \
    CONFIG.Maximum_Latency          {false} \
    CONFIG.C_Latency                {8} \
    CONFIG.C_Rate                   {1} \
    CONFIG.Has_ARESETn              {true} \
    CONFIG.Has_A_TLAST              {true} \
    CONFIG.RESULT_TLAST_Behv        {Pass_A_TLAST} \
] [get_ips acc_fp16_d8]

# 2. FP16 Adder (low-latency variant, LUT-only)
create_ip -name floating_point -vendor xilinx.com -library ip -version 7.1 -module_name add_fp16_d4
set_property -dict [list \
    CONFIG.Operation_Type           {Add_Subtract} \
    CONFIG.Add_Sub_Value            {Add} \
    CONFIG.A_Precision_Type         {Half} \
    CONFIG.C_A_Exponent_Width       {5} \
    CONFIG.C_A_Fraction_Width       {11} \
    CONFIG.Result_Precision_Type    {Half} \
    CONFIG.C_Result_Exponent_Width  {5} \
    CONFIG.C_Result_Fraction_Width  {11} \
    CONFIG.C_Mult_Usage             {No_Usage} \
    CONFIG.Flow_Control             {NonBlocking} \
    CONFIG.Has_RESULT_TREADY        {false} \
    CONFIG.Maximum_Latency          {false} \
    CONFIG.C_Latency                {4} \
    CONFIG.C_Rate                   {1} \
    CONFIG.Has_ARESETn              {true} \
] [get_ips add_fp16_d4]

# 3. FP16 Adder (maximum-latency variant for pipeline alignment)
create_ip -name floating_point -vendor xilinx.com -library ip -version 7.1 -module_name add_fp16_d11
set_property -dict [list \
    CONFIG.Operation_Type           {Add_Subtract} \
    CONFIG.Add_Sub_Value            {Add} \
    CONFIG.A_Precision_Type         {Half} \
    CONFIG.C_A_Exponent_Width       {5} \
    CONFIG.C_A_Fraction_Width       {11} \
    CONFIG.Result_Precision_Type    {Half} \
    CONFIG.C_Result_Exponent_Width  {5} \
    CONFIG.C_Result_Fraction_Width  {11} \
    CONFIG.C_Mult_Usage             {No_Usage} \
    CONFIG.Flow_Control             {NonBlocking} \
    CONFIG.Has_RESULT_TREADY        {false} \
    CONFIG.Maximum_Latency          {true} \
    CONFIG.C_Rate                   {1} \
    CONFIG.Has_ARESETn              {true} \
] [get_ips add_fp16_d11]

# 4. FP16 Multiplier (latency = 4, full DSP usage)
create_ip -name floating_point -vendor xilinx.com -library ip -version 7.1 -module_name mul_fp16_d4
set_property -dict [list \
    CONFIG.Operation_Type           {Multiply} \
    CONFIG.A_Precision_Type         {Half} \
    CONFIG.C_A_Exponent_Width       {5} \
    CONFIG.C_A_Fraction_Width       {11} \
    CONFIG.Result_Precision_Type    {Half} \
    CONFIG.C_Result_Exponent_Width  {5} \
    CONFIG.C_Result_Fraction_Width  {11} \
    CONFIG.C_Mult_Usage             {Full_Usage} \
    CONFIG.Flow_Control             {NonBlocking} \
    CONFIG.Has_RESULT_TREADY        {false} \
    CONFIG.Maximum_Latency          {false} \
    CONFIG.C_Latency                {4} \
    CONFIG.C_Rate                   {1} \
    CONFIG.Has_ARESETn              {true} \
] [get_ips mul_fp16_d4]

# 5. FP16 Multiplier (latency = 6, full DSP usage)
create_ip -name floating_point -vendor xilinx.com -library ip -version 7.1 -module_name mul_fp16_d6
set_property -dict [list \
    CONFIG.Operation_Type           {Multiply} \
    CONFIG.A_Precision_Type         {Half} \
    CONFIG.C_A_Exponent_Width       {5} \
    CONFIG.C_A_Fraction_Width       {11} \
    CONFIG.Result_Precision_Type    {Half} \
    CONFIG.C_Result_Exponent_Width  {5} \
    CONFIG.C_Result_Fraction_Width  {11} \
    CONFIG.C_Mult_Usage             {Full_Usage} \
    CONFIG.Flow_Control             {NonBlocking} \
    CONFIG.Has_RESULT_TREADY        {false} \
    CONFIG.Maximum_Latency          {true} \
    CONFIG.C_Latency                {6} \
    CONFIG.C_Rate                   {1} \
    CONFIG.Has_ARESETn              {true} \
] [get_ips mul_fp16_d6]

generate_target all [get_ips]
puts "Generated all 5 Xilinx FP16 Floating-Point IPs for FireFly-P."
