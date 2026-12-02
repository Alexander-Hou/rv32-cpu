package rv32cpu.stages

import chisel3._
import chisel3.util._
import common.Consts._
import rv32cpu._

/* EX stage
 * 该阶段主要负责：
 * 1. 接收 ID 阶段生成的控制信息
 * 2. 选择最新的源操作数
 * 3. 选择 ALU 输入并执行运算
 * 4. 判断分支/跳转
 * 5. 检查预测是否错误
 * 6.输出 EX/MEM 数据
 */
class EXStage extends Module {
  val io = IO(new Bundle {
    val in = Input(new IDEXBundle)

    /* 前递选择信号，由 ForwardingUnit.scala 产生 
       解决选择哪个来源问题，可能的值：
       REG：使用 ID 阶段读出的寄存器值
       MEM：使用 EX/MEM 结果
       WB ：使用 WB 阶段结果
     */
    val forwardRs1Sel = Input(UInt(2.W))
    val forwardRs2Sel = Input(UInt(2.W))

    // 前递数据
    val memForwardData = Input(UInt(WORD_LEN.W))  // MEM 来源的具体数据
    val wbForwardData = Input(UInt(WORD_LEN.W))  // WB 来源的具体数据

    val out = Output(new EXMEMBundle)

    /* redirect 用于通知 Core：
       1. 当前预测的下一 PC 是否错误
       2. 如果错误，应该跳到哪里
     */
    val redirect = Output(new RedirectBundle)
  })

  // 前递数据选择函数
  private def forwarded(sel: UInt, data: UInt): UInt =
    Mux(sel === ForwardSel.MEM, io.memForwardData,
      Mux(sel === ForwardSel.WB, io.wbForwardData, data))

  // 得到前递后的 rs1 和 rs2
  val rs1 = forwarded(io.forwardRs1Sel, io.in.rs1Data)
  val rs2 = forwarded(io.forwardRs2Sel, io.in.rs2Data)

  // 选择 ALU 的第一个操作数
  val op1_data = MuxCase(0.U(WORD_LEN.W), Seq(
    (io.in.op1Sel === OP1_RS1) -> rs1,
    (io.in.op1Sel === OP1_PC) -> io.in.pc,
    (io.in.op1Sel === OP1_IMZ) -> io.in.imm
  ))

  // 选择 ALU 的第二个操作数
  val op2_data = Mux(io.in.op2Sel === OP2_RS2, rs2,
    Mux(io.in.op2Sel === OP2_X, 0.U, io.in.imm))

  val exe_fun = io.in.exeFun  // 局部别名，要执行的具体运算

  // 控制 ALU 结果选择
  val alu_out = MuxCase(
    0.U(WORD_LEN.W),
    Seq(
      (exe_fun === ALU_ADD) -> (op1_data + op2_data),
      (exe_fun === ALU_SUB) -> (op1_data - op2_data),
      (exe_fun === ALU_AND) -> (op1_data & op2_data),
      (exe_fun === ALU_OR) -> (op1_data | op2_data),
      (exe_fun === ALU_XOR) -> (op1_data ^ op2_data),
      (exe_fun === ALU_SLL) -> (op1_data << op2_data(4, 0))(31, 0),
      (exe_fun === ALU_SRL) -> (op1_data >> op2_data(4, 0)).asUInt,
      (exe_fun === ALU_SRA) -> (op1_data.asSInt >> op2_data(4, 0)).asUInt,
      (exe_fun === ALU_SLT) -> (op1_data.asSInt < op2_data.asSInt).asUInt,
      (exe_fun === ALU_SLTU) -> (op1_data < op2_data).asUInt,
      (exe_fun === ALU_JALR) -> ((op1_data + op2_data) & ~1.U(WORD_LEN.W)),
      (exe_fun === ALU_COPY1) -> op1_data
    )
  )

  val br_target = io.in.pc + io.in.imm  // 计算分支目标
  
  // 计算分支条件
  val br_flg = MuxCase(
    false.B,
    Seq(
      (exe_fun === BR_BEQ) -> (op1_data === op2_data),
      (exe_fun === BR_BNE) -> !(op1_data === op2_data),
      (exe_fun === BR_BLT) -> (op1_data.asSInt < op2_data.asSInt),
      (exe_fun === BR_BGE) -> !(op1_data.asSInt < op2_data.asSInt),
      (exe_fun === BR_BLTU) -> (op1_data < op2_data),
      (exe_fun === BR_BGEU) -> !(op1_data < op2_data)
    )
  )

  /* 计算当前指令的顺序下一条地址，有两个用途：
     1. 普通指令的下一 PC
     2. JAL/JALR 写回 rd 的返回地址
   */
  val pcPlus4 = io.in.pc + 4.U

  // 判断是否为条件分支
  val isBranch = exe_fun >= BR_BEQ && exe_fun <= BR_BGEU
  
  /* 计算真实下一 PC，控制流选择的核心
     优先级：
     1. 无条件跳转
     2. 条件分支成立
     3. 顺序执行
   */
  val actualNextPc = Mux(io.in.isJump, alu_out, Mux(br_flg, br_target, pcPlus4))
  
  /* 产生 redirect：判断是否需要修正 PC
     必须满足四个条件：
     1. 不在复位状态
     2. 当前指令有效，bubble 不能产生跳转
     3. 当前指令是控制流指令
     4. 实际 PC 与预测 PC 不同
   */
  io.redirect.valid := !reset.asBool && io.in.valid && (isBranch || io.in.isJump) &&
    actualNextPc =/= io.in.predictedNextPc

  // 重定向目标就是 EX 阶段算出来的真实下一 PC
  // Core 将其送入 HazardUnit，再送回 IFStage
  io.redirect.target := actualNextPc

  // 输出 EX/MEM 数据
  io.out.valid := io.in.valid
  io.out.pc := io.in.pc
  io.out.inst := io.in.inst
  io.out.aluResult := alu_out
  io.out.storeData := rs2
  io.out.pcPlus4 := pcPlus4
  io.out.rdAddr := io.in.rdAddr
  io.out.memWen := io.in.memWen
  io.out.rfWen := io.in.rfWen
  io.out.wbSel := io.in.wbSel
  io.out.csrCmd := io.in.csrCmd
  io.out.csrAddr := io.in.csrAddr
}
