package rv32cpu

import chisel3._
import common.Consts._

// Bundle 只定义连线结构；四组流水寄存器由 Core 持有。
class PipelineBundle extends Bundle {
  val valid = Bool()  // 当前流水位置是否有指令（true -> 正常指令，false -> bubble）
  val pc = UInt(WORD_LEN.W)  // 当前指令的地址
  val inst = UInt(WORD_LEN.W)  // 保存原始的机器指令
}

// 每个Bundle 都继承自 PipelineBundle
class IFIDBundle extends PipelineBundle {
  val predictedNextPc = UInt(WORD_LEN.W)  // 预测下一条指令取自哪里
}

class IDEXBundle extends PipelineBundle {
  val predictedNextPc = UInt(WORD_LEN.W)  // 继续携带指令预测结果
  val rs1Addr = UInt(ADDR_LEN.W)  // 第一个源寄存器编号
  val rs2Addr = UInt(ADDR_LEN.W)  // 第二个源寄存器编号
  val rdAddr = UInt(ADDR_LEN.W)  // 目的寄存器编号
  val rs1Data = UInt(WORD_LEN.W)  // ID 阶段读到的 rs1 值
  val rs2Data = UInt(WORD_LEN.W)  // ID 阶段读到的 rs2 值
  val usesRs1 = Bool()  // 当前指令是否真正使用 rs1
  val usesRs2 = Bool()  // 当前指令是否真正使用 rs2
  val imm = UInt(WORD_LEN.W)  // 已经经过格式解析和符号扩展的立即数
  val exeFun = UInt(EXE_FUN_LEN.W)  // 告诉 EX 阶段应该执行的运算类型
  val op1Sel = UInt(OP1_LEN.W)  // ALU 第一个操作数选择子
  val op2Sel = UInt(OP2_LEN.W)  // ALU 第二个操作数选择子
  val isJump = Bool()  // 当前指令是否为无条件跳转
  val memWen = Bool()  // 当前指令是否需要向数据内存写入
  val rfWen = Bool()  // 当前指令是否需要写回通用寄存器堆
  val wbSel = UInt(WB_SEL_LEN.W)  // 最终写回寄存器的数据来源
  val csrCmd = UInt(CSR_LEN.W)  // 当前指令对 CSR 的操作类型 
  val csrAddr = UInt(CSR_ADDR_LEN.W)  // CSR 地址
}

class EXMEMBundle extends PipelineBundle {
  val aluResult = UInt(WORD_LEN.W)  // EX 阶段算出的结果
  val storeData = UInt(WORD_LEN.W)  // 要写入内存的数据
  val pcPlus4 = UInt(WORD_LEN.W)  // 当前 PC+4，跳转指令需要在 WB 阶段将返回地址写回寄存器
  val rdAddr = UInt(ADDR_LEN.W)  // 继续携带目的寄存器编号
  val memWen = Bool()  // 继续携带是否写内存的控制信号
  val rfWen = Bool()  // 继续携带是否写通用寄存器的控制信号
  val wbSel = UInt(WB_SEL_LEN.W)  // 继续携带写回数据的选择信号
  val csrCmd = UInt(CSR_LEN.W)  // 继续携带 CSR 操作类型到 MEM 阶段
  val csrAddr = UInt(CSR_ADDR_LEN.W)  // 继续携带 CSR 地址到 MEM 阶段
}

class MEMWBBundle extends PipelineBundle {
  val aluResult = UInt(WORD_LEN.W)  // 从 EX 阶段传来的 ALU 结果
  val memData = UInt(WORD_LEN.W)  // 数据内存读出的值
  val csrData = UInt(WORD_LEN.W)  // CSR 操作之前读到的 CSR 旧值
  val pcPlus4 = UInt(WORD_LEN.W)  // 继续携带跳转指令的返回地址
  val rdAddr = UInt(ADDR_LEN.W)  // 最终写入的通用寄存器编号
  val rfWen = Bool()  // 最终写回使能的一部分
  val wbSel = UInt(WB_SEL_LEN.W)  // 最终写回数据来源
}

// 是否需要改变取指 PC，以及应该跳到哪里
class RedirectBundle extends Bundle {
  val valid = Bool()
  val target = UInt(WORD_LEN.W)  // 新的 PC 目标地址
}

// WB 阶段对寄存器堆的写使能
class RegWriteBundle extends Bundle {
  val wen = Bool()  // 寄存器写使能
  val rdAddr = UInt(ADDR_LEN.W)  // 要写入的目的寄存器编号
  val data = UInt(WORD_LEN.W)  // 最终写回数据
}

// 当前指令需要读取哪些源寄存器
// 不是实际的寄存器值，只是用于旁路和冒险比较的“源寄存器元数据”
class SourceInfo extends Bundle {
  val valid = Bool()  
  val rs1Addr = UInt(ADDR_LEN.W)
  val rs2Addr = UInt(ADDR_LEN.W)
  val usesRs1 = Bool()
  val usesRs2 = Bool()
}

// 描述某个较老的流水线指令是否会产生一个可供后续使用的寄存器结果
class ProducerInfo extends Bundle {
  val valid = Bool()  // 生产者槽位中是否有有效指令
  val rfWen = Bool()  // 表示该指令是否会写通用寄存器
  val rdAddr = UInt(ADDR_LEN.W)  // 该生产者要写入的目的寄存器
  val resultReady = Bool()  // 仅表示结果可前递，不是 ready/valid 握手。
}

// EX 阶段操作数前递选择编码
object ForwardSel {
  val REG = 0.U(2.W)  // 使用 ID 阶段读出的原始寄存器的值
  val MEM = 1.U(2.W)  // 使用 EX/MEM 中的结果
  val WB = 2.U(2.W)  // 使用 MEM/WB 阶段的结果
}
