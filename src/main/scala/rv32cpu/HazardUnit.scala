package rv32cpu

import chisel3._

/* HazardUnit：
   1. 检测无法通过前递解决的数据冒险
   2. 处理分支、跳转和异常产生的流水线重定向
 */
class HazardUnit extends Module {
  val io = IO(new Bundle {
    val idSource = Input(new SourceInfo) // ID 阶段当前指令需要读取哪些源寄存器
    val exProducer = Input(new ProducerInfo) // EX 阶段当前指令将会产生什么结果
    val exRedirect = Input(new RedirectBundle)
    val memRedirect =
      Input(new RedirectBundle) // 表示 MEM 阶段产生的控制流重定向，当前主要是 ECALL
    val pcStall = Output(Bool()) // 暂停 IF 阶段 PC
    val ifidHold = Output(Bool()) // 保持 IF/ID 寄存器不变
    val ifidFlush = Output(Bool()) // 清空 IF/ID
    val idexFlush = Output(Bool()) // 清空 ID/EX，插入 bubble
    val exmemFlush = Output(Bool()) // 清空 EX/MEM
    val redirect = Output(new RedirectBundle) // 向 IF 阶段发送最终的重定向请求
  })

  // ID 阶段指令使用的 rs1/rs2，是否等于 EX 阶段指令将写入的 rd
  val dependency =
    (io.idSource.usesRs1 && io.idSource.rs1Addr === io.exProducer.rdAddr) ||
      (io.idSource.usesRs2 && io.idSource.rs2Addr === io.exProducer.rdAddr)

  /* 判断是否是“晚到结果”，只有以下条件同时成立，才需要暂停：
     1. ID 指令有效，bubble 不需要暂停
     2. EX 指令有效，没有生产者就没有依赖
     3. EX 指令要会写寄存器，像 SW、BEQ 这类不写寄存器的指令不可能造成寄存器数据冒险
     4. 目的寄存器不是 x0，写 x0 没有实际效果
     5. 结果还没有准备好
     6. 确实存在寄存器依赖
   */
  val lateUse =
    io.idSource.valid && io.exProducer.valid && io.exProducer.rfWen &&
      io.exProducer.rdAddr =/= 0.U && !io.exProducer.resultReady && dependency

  // 更老的 MEM ECALL 优先于 EX 纠正；任何纠正都优先于暂停
  io.redirect := io.exRedirect
  when(io.memRedirect.valid) { 
    io.redirect := io.memRedirect 
  }

  val redirecting = io.redirect.valid  // 当前是否存在有效的 redirect
  io.pcStall := lateUse && !redirecting
  io.ifidHold := lateUse && !redirecting
  io.ifidFlush := redirecting
  io.idexFlush := redirecting || lateUse
  io.exmemFlush := io.memRedirect.valid
}
