package rv32cpu.stages

import chisel3._
import chisel3.util._
import common.Consts._
import common.Instructions._
import rv32cpu._

/* IF stage
 * 该阶段主要负责：
 * 1. 保存 PC
 * 2. 根据 PC 从指令内存取指
 * 3. 预测下一条 PC
 * 4. 响应暂停
 * 5. 相应控制流重定向
 * 6. 输出 IF/ID 流水线数据
 */
class IFStage extends Module {
  val io = IO(new Bundle {
    val imem = Flipped(new ImemPortIO)
    val stall = Input(Bool()) // 当前是否需要暂停取指，来源是 HazardUnit
    val redirect = Input(new RedirectBundle)
    val out = Output(new IFIDBundle)
  })

  val pcReg = RegInit(START_ADDR)
  val inst = io.imem.inst
  io.imem.addr := pcReg

  // 判断当前是否为条件分支
  // 先创建分支指令集合，再分别比较当前指令，然后进行 OR 合并
  val isBranch =
    Seq(BEQ, BNE, BLT, BGE, BLTU, BGEU).map(inst === _).reduce(_ || _)

  // 构造 B-type 立即数
  val immB = Cat(
    Fill(19, inst(31)),
    inst(31),
    inst(7),
    inst(30, 25),
    inst(11, 8),
    0.U(1.W)
  )

  // 构造 J-type 立即数
  val immJ = Cat(
    Fill(11, inst(31)),
    inst(31),
    inst(19, 12),
    inst(20),
    inst(30, 21),
    0.U(1.W)
  )

  // 计算预测下一 PC
  val predictedNextPc =
    Mux(isBranch, pcReg + immB, Mux(inst === JAL, pcReg + immJ, pcReg + 4.U))

  // 更新 PC：redirect 优先
  // redirect 表示当前取指路径已经错误，必须转到正确地址
  // stall 只是表示暂时不要继续推进
  // 如果两个信号同时出现，优先恢复正确的控制流
  when(io.redirect.valid) {
    pcReg := io.redirect.target
  }.elsewhen(!io.stall) {
    pcReg := predictedNextPc
  }

  io.out.valid := !reset.asBool
  io.out.pc := pcReg
  io.out.inst := inst
  // 该字段描述的是当前这条指令当时被预测的下一 PC，它不能被其他更老的指令的 redirect 改写
  io.out.predictedNextPc := predictedNextPc
}
