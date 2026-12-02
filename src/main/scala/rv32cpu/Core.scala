package rv32cpu

import chisel3._
import common.Consts._
import rv32cpu.stages._

class Core(debug: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val imem = Flipped(new ImemPortIO)
    val dmem = Flipped(new DmemPortIO)
    val exit = Output(Bool())
    val gp = Output(UInt(WORD_LEN.W))
  })

  // 实例化五个流水级模块
  val ifStage = Module(new IFStage)
  val idStage = Module(new IDStage)
  val exStage = Module(new EXStage)
  val memStage = Module(new MEMStage)
  val wbStage = Module(new WBStage)

  // 实例化旁路和冒险模块
  val forwarding = Module(new ForwardingUnit)
  val hazard = Module(new HazardUnit)

  private def bubble[T <: PipelineBundle](gen: T): T = {
    val result = WireDefault(0.U.asTypeOf(gen))
    result.inst := BUBBLE
    result
  }
  val ifidBubble = bubble(new IFIDBundle)
  val idexBubble = bubble(new IDEXBundle)
  val exmemBubble = bubble(new EXMEMBundle)
  val memwbBubble = bubble(new MEMWBBundle)

  // 流水线寄存器
  val ifidReg = RegInit(ifidBubble)
  val idexReg = RegInit(idexBubble)
  val exmemReg = RegInit(exmemBubble)
  val memwbReg = RegInit(memwbBubble)

  io.imem <> ifStage.io.imem
  io.dmem <> memStage.io.dmem
  idStage.io.in := ifidReg
  exStage.io.in := idexReg
  memStage.io.in := exmemReg
  wbStage.io.in := memwbReg
  idStage.io.wb := wbStage.io.wb

  // 提取消费者信息
  private def sourceInfo(in: IDEXBundle): SourceInfo = {
    val result = Wire(new SourceInfo)
    result.valid := in.valid
    result.rs1Addr := in.rs1Addr
    result.rs2Addr := in.rs2Addr
    result.usesRs1 := in.usesRs1
    result.usesRs2 := in.usesRs2
    result
  }

  // 提取生产者信息
  private def producerInfo(valid: Bool, wen: Bool, rd: UInt, ready: Bool): ProducerInfo = {
    val result = Wire(new ProducerInfo)
    result.valid := valid
    result.rfWen := wen
    result.rdAddr := rd
    result.resultReady := ready
    result
  }

  // 哪些写回类型的结果，在 EX 结束时就已经可以使用？
  private def earlyResult(sel: UInt): Bool = (sel === WB_ALU || sel === WB_PC)

  // 连接 ForwardingUnit
  // 提供位于 ID/EX 位置的消费者信息
  forwarding.io.source := sourceInfo(idexReg)

  // 提供位于 EX/MEM 位置的生产者信息
  forwarding.io.mem := producerInfo(exmemReg.valid, exmemReg.rfWen,
    exmemReg.rdAddr, earlyResult(exmemReg.wbSel))

  // 提供位于 MEM/WB 位置的生产者信息
  forwarding.io.wb := producerInfo(memwbReg.valid, memwbReg.rfWen, memwbReg.rdAddr, true.B)
  exStage.io.forwardRs1Sel := forwarding.io.forwardRs1Sel
  exStage.io.forwardRs2Sel := forwarding.io.forwardRs2Sel
  exStage.io.memForwardData := Mux(exmemReg.wbSel === WB_PC, exmemReg.pcPlus4, exmemReg.aluResult)
  exStage.io.wbForwardData := wbStage.io.wb.data

  // 连接 HazardUnit
  hazard.io.idSource := sourceInfo(idStage.io.out)
  hazard.io.exProducer := producerInfo(idexReg.valid, idexReg.rfWen,
    idexReg.rdAddr, earlyResult(idexReg.wbSel))
  hazard.io.exRedirect := exStage.io.redirect
  hazard.io.memRedirect := memStage.io.redirect
  ifStage.io.stall := hazard.io.pcStall
  ifStage.io.redirect := hazard.io.redirect

  // flush 修改寄存器的下一状态；当前较老指令仍正常向后推进。
  when(hazard.io.ifidFlush) {
    ifidReg := ifidBubble
  }.elsewhen(!hazard.io.ifidHold) {
    ifidReg := ifStage.io.out
  }
  idexReg := Mux(hazard.io.idexFlush, idexBubble, idStage.io.out)
  exmemReg := Mux(hazard.io.exmemFlush, exmemBubble, exStage.io.out)
  memwbReg := memStage.io.out

  io.gp := idStage.io.gp
  // 在 0x44 指令完成 WB 的时钟沿后报告退出，避免取指误预测提前退出。
  io.exit := RegNext(wbStage.io.exitHit, false.B)

  if (debug) {
    printf(p"IF  valid=${ifStage.io.out.valid} pc=0x${Hexadecimal(ifStage.io.out.pc)} inst=0x${Hexadecimal(ifStage.io.out.inst)} predicted=0x${Hexadecimal(ifStage.io.out.predictedNextPc)}\n")
    printf(p"ID  valid=${ifidReg.valid} pc=0x${Hexadecimal(ifidReg.pc)} inst=0x${Hexadecimal(ifidReg.inst)}\n")
    printf(p"EX  valid=${idexReg.valid} pc=0x${Hexadecimal(idexReg.pc)} inst=0x${Hexadecimal(idexReg.inst)}\n")
    printf(p"MEM valid=${exmemReg.valid} pc=0x${Hexadecimal(exmemReg.pc)} inst=0x${Hexadecimal(exmemReg.inst)}\n")
    printf(p"WB  valid=${memwbReg.valid} pc=0x${Hexadecimal(memwbReg.pc)} inst=0x${Hexadecimal(memwbReg.inst)}\n")
    printf(p"stall=${hazard.io.pcStall} redirect=${hazard.io.redirect.valid} target=0x${Hexadecimal(hazard.io.redirect.target)} wb.wen=${wbStage.io.wb.wen} rd=${wbStage.io.wb.rdAddr} data=0x${Hexadecimal(wbStage.io.wb.data)} gp=${io.gp}\n")
  }
}
