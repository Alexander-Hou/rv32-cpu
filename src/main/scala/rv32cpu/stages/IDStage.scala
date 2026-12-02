package rv32cpu.stages

import chisel3._
import chisel3.util._
import common.Consts._
import common.Instructions._
import rv32cpu._

/* ID stage
 * 该阶段主要负责：
 * 1. 从 inst 提取 rs1、rs2、rd
 * 2. 从寄存器堆读取 rs1Data、rs2Data
 * 3. 根据指令格式生成并扩展立即数
 * 4. 用 ListLookup 生成控制信号
 * 5. 将数据和控制信号打包为 IDEXBundle
 */
class IDStage extends Module {
  val io = IO(new Bundle {
    val in = Input(new IFIDBundle)
    val wb = Input(new RegWriteBundle)
    val out = Output(new IDEXBundle)
    val gp = Output(UInt(WORD_LEN.W))
  })

  val regfile = Mem(32, UInt(WORD_LEN.W))
  val inst = io.in.inst
  val rs1Addr = inst(19, 15)  // 提取寄存器 1 的编号
  val rs2Addr = inst(24, 20)  // 提取寄存器 2 的编号

  // 读取函数，读取 x0 优先级最高，其次是 WB->ID 读旁路，最后是其他情况
  private def read(addr: UInt): UInt =
    Mux(addr === 0.U, 0.U, Mux((io.wb.wen && io.wb.rdAddr === addr), io.wb.data, regfile(addr)))

  // WB 写入寄存器堆
  when(!reset.asBool && io.wb.wen && io.wb.rdAddr =/= 0.U) {
    regfile(io.wb.rdAddr) := io.wb.data
  }

  io.gp := regfile(3)

  // 将不同的格式的立即数恢复到 32 位
  val imm_i = inst(31, 20)
  val imm_i_sext = Cat(Fill(20, imm_i(11)), imm_i)
  val imm_s = Cat(inst(31, 25), inst(11, 7))
  val imm_s_sext = Cat(Fill(20, imm_s(11)), imm_s)
  val imm_b = Cat(inst(31), inst(7), inst(30, 25), inst(11, 8))
  val imm_b_sext = Cat(Fill(19, imm_b(11)), imm_b, 0.U(1.W))
  val imm_j = Cat(inst(31), inst(19, 12), inst(20), inst(30, 21))
  val imm_j_sext = Cat(Fill(11, imm_j(19)), imm_j, 0.U(1.W))
  val imm_u = inst(31, 12)
  val imm_u_shifted = Cat(imm_u, Fill(12, 0.U))
  val imm_z = inst(19, 15)
  val imm_z_uext = Cat(Fill(27, 0.U), imm_z)

  // 译码表生成七个控制字段
  val csignals = ListLookup(
    inst,
    List(ALU_X, OP1_X, OP2_X, MEN_X, REN_X, WB_X, CSR_X),
    Array(
      LW -> List(ALU_ADD, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_MEM, CSR_X),
      SW -> List(ALU_ADD, OP1_RS1, OP2_IMS, MEN_S, REN_X, WB_X, CSR_X),
      ADD -> List(ALU_ADD, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      ADDI -> List(ALU_ADD, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_ALU, CSR_X),
      SUB -> List(ALU_SUB, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      AND -> List(ALU_AND, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      OR -> List(ALU_OR, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      XOR -> List(ALU_XOR, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      ANDI -> List(ALU_AND, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_ALU, CSR_X),
      ORI -> List(ALU_OR, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_ALU, CSR_X),
      XORI -> List(ALU_XOR, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_ALU, CSR_X),
      SLL -> List(ALU_SLL, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      SRL -> List(ALU_SRL, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      SRA -> List(ALU_SRA, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      SLLI -> List(ALU_SLL, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_ALU, CSR_X),
      SRLI -> List(ALU_SRL, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_ALU, CSR_X),
      SRAI -> List(ALU_SRA, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_ALU, CSR_X),
      SLT -> List(ALU_SLT, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      SLTU -> List(ALU_SLTU, OP1_RS1, OP2_RS2, MEN_X, REN_S, WB_ALU, CSR_X),
      SLTI -> List(ALU_SLT, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_ALU, CSR_X),
      SLTIU -> List(ALU_SLTU, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_ALU, CSR_X),
      BEQ -> List(BR_BEQ, OP1_RS1, OP2_RS2, MEN_X, REN_X, WB_X, CSR_X),
      BNE -> List(BR_BNE, OP1_RS1, OP2_RS2, MEN_X, REN_X, WB_X, CSR_X),
      BGE -> List(BR_BGE, OP1_RS1, OP2_RS2, MEN_X, REN_X, WB_X, CSR_X),
      BGEU -> List(BR_BGEU, OP1_RS1, OP2_RS2, MEN_X, REN_X, WB_X, CSR_X),
      BLT -> List(BR_BLT, OP1_RS1, OP2_RS2, MEN_X, REN_X, WB_X, CSR_X),
      BLTU -> List(BR_BLTU, OP1_RS1, OP2_RS2, MEN_X, REN_X, WB_X, CSR_X),
      JAL -> List(ALU_ADD, OP1_PC, OP2_IMJ, MEN_X, REN_S, WB_PC, CSR_X),
      JALR -> List(ALU_JALR, OP1_RS1, OP2_IMI, MEN_X, REN_S, WB_PC, CSR_X),
      LUI -> List(ALU_ADD, OP1_X, OP2_IMU, MEN_X, REN_S, WB_ALU, CSR_X),
      AUIPC -> List(ALU_ADD, OP1_PC, OP2_IMU, MEN_X, REN_S, WB_ALU, CSR_X),
      CSRRW -> List(ALU_COPY1, OP1_RS1, OP2_X, MEN_X, REN_S, WB_CSR, CSR_W),
      CSRRWI -> List(ALU_COPY1, OP1_IMZ, OP2_X, MEN_X, REN_S, WB_CSR, CSR_W),
      CSRRS -> List(ALU_COPY1, OP1_RS1, OP2_X, MEN_X, REN_S, WB_CSR, CSR_S),
      CSRRSI -> List(ALU_COPY1, OP1_IMZ, OP2_X, MEN_X, REN_S, WB_CSR, CSR_S),
      CSRRC -> List(ALU_COPY1, OP1_RS1, OP2_X, MEN_X, REN_S, WB_CSR, CSR_C),
      CSRRCI -> List(ALU_COPY1, OP1_IMZ, OP2_X, MEN_X, REN_S, WB_CSR, CSR_C),
      ECALL -> List(ALU_X, OP1_X, OP2_X, MEN_X, REN_X, WB_X, CSR_E)
    )
  )

  // 解码，产生控制信号
  val exe_fun :: op1_sel :: op2_sel :: mem_wen :: rf_wen :: wb_sel :: csr_cmd :: Nil =
    csignals

  // 通过范围判断是否为分支
  val isBranch = exe_fun >= BR_BEQ && exe_fun <= BR_BGEU
  
  // 选出当前指令真正使用的立即数
  val imm = MuxCase(0.U(WORD_LEN.W), Seq(
    isBranch -> imm_b_sext,
    (op1_sel === OP1_IMZ) -> imm_z_uext,
    (op2_sel === OP2_IMI) -> imm_i_sext,
    (op2_sel === OP2_IMS) -> imm_s_sext,
    (op2_sel === OP2_IMJ) -> imm_j_sext,
    (op2_sel === OP2_IMU) -> imm_u_shifted
  ))

  // 输出到 ID/EX
  io.out.valid := io.in.valid
  io.out.pc := io.in.pc
  io.out.inst := inst
  io.out.predictedNextPc := io.in.predictedNextPc
  io.out.rs1Addr := rs1Addr
  io.out.rs2Addr := rs2Addr
  io.out.rdAddr := inst(11, 7)
  io.out.rs1Data := read(rs1Addr)
  io.out.rs2Data := read(rs2Addr)
  io.out.usesRs1 := (op1_sel === OP1_RS1)
  io.out.usesRs2 := (op2_sel === OP2_RS2 || mem_wen === MEN_S)
  io.out.imm := imm
  io.out.exeFun := exe_fun
  io.out.op1Sel := op1_sel
  io.out.op2Sel := op2_sel
  io.out.isJump := (inst === JAL || inst === JALR)
  io.out.memWen := (mem_wen === MEN_S)
  io.out.rfWen := (rf_wen === REN_S)
  io.out.wbSel := wb_sel
  io.out.csrCmd := csr_cmd
  io.out.csrAddr := inst(31, 20)
}
