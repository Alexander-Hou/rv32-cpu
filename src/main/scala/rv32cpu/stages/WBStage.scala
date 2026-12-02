package rv32cpu.stages

import chisel3._
import chisel3.util._
import common.Consts._
import rv32cpu._

/* WB stage
 * 该阶段主要负责：
 * 选择最终结果，写回寄存器
 */
class WBStage extends Module {
  val io = IO(new Bundle {
    val in = Input(new MEMWBBundle)
    val wb = Output(new RegWriteBundle)
    val exitHit = Output(Bool())
  })

  io.wb.wen := !reset.asBool && io.in.valid && io.in.rfWen && io.in.rdAddr =/= 0.U
  io.wb.rdAddr := io.in.rdAddr
  io.wb.data := MuxCase(io.in.aluResult, Seq(
    (io.in.wbSel === WB_MEM) -> io.in.memData,
    (io.in.wbSel === WB_PC) -> io.in.pcPlus4,
    (io.in.wbSel === WB_CSR) -> io.in.csrData
  ))
  io.exitHit := !reset.asBool && io.in.valid && io.in.pc === 0x44.U
}
