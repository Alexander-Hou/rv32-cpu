package rv32cpu

import chisel3._

/* ForwardingUnit：
   结果已经产生，但还没有写回寄存器时，直接旁路给 EX
   这是一个组合控制模块，它本身不保存寄存器，也不传递数据 
   只生成两个选择信号：rs1 应该使用哪个来源和 rs2 应该使用哪个来源
   数据多路选择器位于 EXStage
 */
class ForwardingUnit extends Module {
  val io = IO(new Bundle {
    val source = Input(new SourceInfo)  // 表示当前位于 EX 阶段的指令需要哪些源寄存器
    val mem = Input(new ProducerInfo)  // 表示 EX/MEM 中较老的指令是否会产生寄存器结果
    val wb = Input(new ProducerInfo)  // 表示 MEM/WB 中较老的指令是否会写寄存器
    val forwardRs1Sel = Output(UInt(2.W))  // 输出选择信号
    val forwardRs2Sel = Output(UInt(2.W))  // 输出选择信号
  })

  // select 函数负责为一个源寄存器生成前递选择信号
  private def select(addr: UInt, used: Bool): UInt = {
    /* 判断源操作数是否有效，只有三个条件同时满足才需要检查前递：
       1. 当前指令有效，bubble 不需要前递
       2. 当前指令确实使用这个源寄存器
       3. 源寄存器不是 x0
     */
    val active = io.source.valid && used && addr =/= 0.U

    /* 检查 MEM 阶段是否匹配：
       1. 源操作数有效
       2. EX/MEM 中的指令有效，不能是 bubble
       3. EX/MEM 中的指令会写寄存器
       4. EX/MEM 的 rd 正好等于 addr
     */
    val memMatch = active && io.mem.valid && io.mem.rfWen && io.mem.rdAddr === addr

    /* 检查 WB 阶段是否匹配：
       含义和 MEM 阶段类似，只是生产者位于 WB 阶段
     */
    val wbMatch = active && io.wb.valid && io.wb.rfWen && io.wb.rdAddr === addr

    // 如果没有匹配到 MEM 或 WB，不旁路，默认使用 ID 阶段读取的寄存器值
    val sel = WireDefault(ForwardSel.REG)
    when(memMatch) {
      // 优先检查 MEM 结果是否可用，MEM 中的指令比 WB 中的指令更新
      when(io.mem.resultReady) { sel := ForwardSel.MEM }
      // ForwardingUnit 不负责等待，如果结果没准备好，HazardUnit 必须提前阻塞。
      assert(io.mem.resultReady, "EX consumed a late result without a hazard stall")
    }.elsewhen(wbMatch && io.wb.resultReady) {
      sel := ForwardSel.WB
    }
    sel
  }

  io.forwardRs1Sel := select(io.source.rs1Addr, io.source.usesRs1)
  io.forwardRs2Sel := select(io.source.rs2Addr, io.source.usesRs2)
}
