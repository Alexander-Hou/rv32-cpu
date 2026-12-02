package rv32cpu.stages

import chisel3._
import chisel3.util._
import common.Consts._
import rv32cpu._

/* MEM stage 
 * 该阶段主要负责：
 * 1. 访问数据内存
 * 2. 处理 CSR
 * 3. 产生异常跳转
 */
class MEMStage extends Module {
  val io = IO(new Bundle {
    val in = Input(new EXMEMBundle)
    val dmem = Flipped(new DmemPortIO)
    val out = Output(new MEMWBBundle)
    val redirect = Output(new RedirectBundle)
  })

  val active = io.in.valid && !reset.asBool
  io.dmem.addr := io.in.aluResult
  io.dmem.wdata := io.in.storeData
  io.dmem.wen := Mux((active && io.in.memWen), MEN_S, MEN_X)

  // 简化 CSR 语义与原 Core 一致，所有 CSR 访问在 MEM 顺序完成。
  val csrRegfile = Mem(4096, UInt(WORD_LEN.W))
  val isEcall = io.in.csrCmd === CSR_E
  val csrAddr = Mux(isEcall, 0x342.U(CSR_ADDR_LEN.W), io.in.csrAddr)
  val csrData = Mux(csrAddr === 0xf14.U, 0.U, csrRegfile(csrAddr))
  val csrWriteData = MuxCase(0.U(WORD_LEN.W), Seq(
    (io.in.csrCmd === CSR_W) -> io.in.aluResult,
    (io.in.csrCmd === CSR_S) -> (csrData | io.in.aluResult),
    (io.in.csrCmd === CSR_C) -> (csrData & ~io.in.aluResult),
    isEcall -> 11.U(WORD_LEN.W)
  ))
  when(active && io.in.csrCmd =/= CSR_X) {
    csrRegfile(csrAddr) := csrWriteData
  }
  io.redirect.valid := active && isEcall
  io.redirect.target := csrRegfile(0x305)

  io.out.valid := io.in.valid
  io.out.pc := io.in.pc
  io.out.inst := io.in.inst
  io.out.aluResult := io.in.aluResult
  io.out.memData := io.dmem.rdata
  io.out.csrData := csrData
  io.out.pcPlus4 := io.in.pcPlus4
  io.out.rdAddr := io.in.rdAddr
  io.out.rfWen := io.in.rfWen
  io.out.wbSel := io.in.wbSel
}
