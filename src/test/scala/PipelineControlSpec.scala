package pipelinecontrolspec

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec
import rv32cpu._

class PipelineControlSpec extends AnyFlatSpec with ChiselSim {
  private def source(s: SourceInfo, valid: Boolean, rs1: Int, rs2: Int,
                     use1: Boolean = true, use2: Boolean = true): Unit = {
    s.valid.poke(valid.B)
    s.rs1Addr.poke(rs1.U)
    s.rs2Addr.poke(rs2.U)
    s.usesRs1.poke(use1.B)
    s.usesRs2.poke(use2.B)
  }
  private def producer(p: ProducerInfo, valid: Boolean, rd: Int,
                       ready: Boolean = true, wen: Boolean = true): Unit = {
    p.valid.poke(valid.B)
    p.rfWen.poke(wen.B)
    p.rdAddr.poke(rd.U)
    p.resultReady.poke(ready.B)
  }

  private def expectHazard(c: HazardUnit, stall: Boolean = false,
                           redirectTarget: Option[BigInt] = None,
                           flushExmem: Boolean = false): Unit = {
    val redirecting = redirectTarget.isDefined
    c.io.pcStall.expect(stall.B)
    c.io.ifidHold.expect(stall.B)
    c.io.ifidFlush.expect(redirecting.B)
    c.io.idexFlush.expect((stall || redirecting).B)
    c.io.exmemFlush.expect(flushExmem.B)
    c.io.redirect.valid.expect(redirecting.B)
    // valid=false 时 target 不参与控制，不约束无效请求的地址。
    redirectTarget.foreach(target => c.io.redirect.target.expect(target.U))
  }

  "ForwardingUnit" should "select each source independently and prefer the nearest producer" in {
    simulate(new ForwardingUnit) { c =>
      source(c.io.source, true, 1, 2)
      producer(c.io.mem, true, 1)
      producer(c.io.wb, true, 2)
      c.io.forwardRs1Sel.expect(ForwardSel.MEM)
      c.io.forwardRs2Sel.expect(ForwardSel.WB)
      producer(c.io.wb, true, 1)
      c.io.forwardRs1Sel.expect(ForwardSel.MEM)
      c.io.forwardRs2Sel.expect(ForwardSel.REG)
      producer(c.io.mem, false, 1)
      c.io.forwardRs1Sel.expect(ForwardSel.WB)
      producer(c.io.mem, true, 1, wen = false)
      c.io.forwardRs1Sel.expect(ForwardSel.WB)
      source(c.io.source, true, 1, 1, use1 = false)
      c.io.forwardRs1Sel.expect(ForwardSel.REG)
      c.io.forwardRs2Sel.expect(ForwardSel.WB)
      source(c.io.source, false, 1, 1)
      c.io.forwardRs1Sel.expect(ForwardSel.REG)
      c.io.forwardRs2Sel.expect(ForwardSel.REG)
      source(c.io.source, true, 0, 0)
      producer(c.io.mem, true, 0)
      producer(c.io.wb, true, 0)
      c.io.forwardRs1Sel.expect(ForwardSel.REG)
      c.io.forwardRs2Sel.expect(ForwardSel.REG)

      // 未就绪近端命中禁止退回旧值；此组合不跨时钟沿，正常 Core 应提前暂停。
      source(c.io.source, true, 1, 1)
      producer(c.io.mem, true, 1, ready = false)
      producer(c.io.wb, true, 1)
      c.io.forwardRs1Sel.expect(ForwardSel.REG)
      c.io.forwardRs2Sel.expect(ForwardSel.REG)
      source(c.io.source, false, 1, 1)
      c.clock.step(1)
    }
  }

  it should "compare all register addresses independently for MEM and WB forwarding" in {
    simulate(new ForwardingUnit) { c =>
      for (rd <- 0 until 32; rs <- 0 until 32) {
        withClue(s"rd=$rd, rs1=$rs, rs2=${31 - rs}: ") {
          source(c.io.source, true, rs, 31 - rs)
          // 同时覆盖无匹配、单源匹配、x0 与 x31 边界。
          producer(c.io.mem, true, rd)
          producer(c.io.wb, false, rd)
          c.io.forwardRs1Sel.expect(if (rs == rd && rd != 0) ForwardSel.MEM else ForwardSel.REG)
          c.io.forwardRs2Sel.expect(if (31 - rs == rd && rd != 0) ForwardSel.MEM else ForwardSel.REG)
          producer(c.io.mem, false, rd)
          producer(c.io.wb, true, rd)
          c.io.forwardRs1Sel.expect(if (rs == rd && rd != 0) ForwardSel.WB else ForwardSel.REG)
          c.io.forwardRs2Sel.expect(if (31 - rs == rd && rd != 0) ForwardSel.WB else ForwardSel.REG)
        }
      }
    }
  }

  it should "gate both operands by source validity and independent use flags" in {
    simulate(new ForwardingUnit) { c =>
      for (valid <- Seq(false, true); use1 <- Seq(false, true); use2 <- Seq(false, true)) {
        withClue(s"valid=$valid, usesRs1=$use1, usesRs2=$use2: ") {
          source(c.io.source, valid, 7, 31, use1, use2)
          producer(c.io.mem, true, 7)
          producer(c.io.wb, true, 31)
          c.io.forwardRs1Sel.expect(if (valid && use1) ForwardSel.MEM else ForwardSel.REG)
          c.io.forwardRs2Sel.expect(if (valid && use2) ForwardSel.WB else ForwardSel.REG)
          producer(c.io.mem, true, 31)
          producer(c.io.wb, true, 7)
          c.io.forwardRs1Sel.expect(if (valid && use1) ForwardSel.WB else ForwardSel.REG)
          c.io.forwardRs2Sel.expect(if (valid && use2) ForwardSel.MEM else ForwardSel.REG)
          c.clock.step(1)
        }
      }
    }
  }

  it should "qualify producers and never bypass a newer unready match with stale WB data" in {
    simulate(new ForwardingUnit) { c =>
      source(c.io.source, true, 9, 9)
      for {
        memValid <- Seq(false, true)
        memWen <- Seq(false, true)
        memReady <- Seq(false, true)
        wbValid <- Seq(false, true)
        wbWen <- Seq(false, true)
        wbReady <- Seq(false, true)
      } {
        withClue(s"MEM=($memValid,$memWen,$memReady), WB=($wbValid,$wbWen,$wbReady): ") {
          producer(c.io.mem, memValid, 9, memReady, memWen)
          producer(c.io.wb, wbValid, 9, wbReady, wbWen)
          val expected = (memValid && memWen, memReady, wbValid && wbWen && wbReady) match {
            case (true, true, _) => ForwardSel.MEM
            case (true, false, _) => ForwardSel.REG
            case (false, _, true) => ForwardSel.WB
            case _ => ForwardSel.REG
          }
          c.io.forwardRs1Sel.expect(expected)
          c.io.forwardRs2Sel.expect(expected)
          // 未就绪 MEM 命中是非法消费；这里只检查组合选择，不跨时钟沿。
        }
      }
      // 不相关的未就绪 MEM 不能遮蔽合法 WB 前递。
      producer(c.io.mem, true, 10, ready = false)
      producer(c.io.wb, true, 9)
      c.io.forwardRs1Sel.expect(ForwardSel.WB)
      c.io.forwardRs2Sel.expect(ForwardSel.WB)
      c.clock.step(1)
    }
  }

  "HazardUnit" should "interlock only actual late dependencies and prioritize older redirects" in {
    simulate(new HazardUnit) { c =>
      source(c.io.idSource, true, 5, 6)
      producer(c.io.exProducer, true, 5, ready = false)
      c.io.exRedirect.valid.poke(false.B)
      c.io.exRedirect.target.poke(0x100.U)
      c.io.memRedirect.valid.poke(false.B)
      c.io.memRedirect.target.poke(0x200.U)
      c.io.pcStall.expect(true.B)
      c.io.ifidHold.expect(true.B)
      c.io.idexFlush.expect(true.B)
      c.io.ifidFlush.expect(false.B)
      c.io.exmemFlush.expect(false.B)
      c.io.redirect.valid.expect(false.B)

      source(c.io.idSource, true, 5, 6, use1 = false)
      c.io.pcStall.expect(false.B)
      producer(c.io.exProducer, true, 6, ready = false)
      c.io.pcStall.expect(true.B) // rs2 包括 SW 写数据。
      producer(c.io.exProducer, true, 6, ready = true)
      c.io.pcStall.expect(false.B)
      producer(c.io.exProducer, false, 6, ready = false)
      c.io.pcStall.expect(false.B)
      producer(c.io.exProducer, true, 6, ready = false, wen = false)
      c.io.pcStall.expect(false.B)
      source(c.io.idSource, false, 5, 6)
      producer(c.io.exProducer, true, 6, ready = false)
      c.io.pcStall.expect(false.B)
      source(c.io.idSource, true, 0, 0)
      producer(c.io.exProducer, true, 0, ready = false)
      c.io.pcStall.expect(false.B)

      source(c.io.idSource, true, 5, 6)
      producer(c.io.exProducer, true, 5, ready = false)
      c.io.exRedirect.valid.poke(true.B)
      c.io.pcStall.expect(false.B)
      c.io.ifidHold.expect(false.B)
      c.io.ifidFlush.expect(true.B)
      c.io.idexFlush.expect(true.B)
      c.io.exmemFlush.expect(false.B)
      c.io.redirect.valid.expect(true.B)
      c.io.redirect.target.expect(0x100.U)
      c.io.memRedirect.valid.poke(true.B)
      c.io.redirect.target.expect(0x200.U)
      c.io.exmemFlush.expect(true.B)
      c.io.exRedirect.valid.poke(false.B)
      c.io.redirect.target.expect(0x200.U)
      c.io.pcStall.expect(false.B)
      c.io.ifidFlush.expect(true.B)
      c.io.idexFlush.expect(true.B)
    }
  }

  it should "check every late dependency qualifier and every register address" in {
    simulate(new HazardUnit) { c =>
      c.io.exRedirect.valid.poke(false.B)
      c.io.exRedirect.target.poke(0.U)
      c.io.memRedirect.valid.poke(false.B)
      c.io.memRedirect.target.poke(0.U)

      // 每个源分别扫描完整 5 位地址空间，包含无依赖、x0、x31。
      for (rd <- 0 until 32; rs <- 0 until 32; first <- Seq(false, true)) {
        withClue(s"rd=$rd, rs1=$rs, rs2=${31 - rs}, first=$first: ") {
          source(c.io.idSource, true, rs, 31 - rs, use1 = first, use2 = !first)
          producer(c.io.exProducer, true, rd, ready = false)
          val usedRegister = if (first) rs else 31 - rs
          expectHazard(c, stall = rd != 0 && rd == usedRegister)
        }
      }

      // 两个源均匹配，穷举有效性、写使能、就绪与源使用标志。
      for {
        idValid <- Seq(false, true)
        exValid <- Seq(false, true)
        wen <- Seq(false, true)
        ready <- Seq(false, true)
        use1 <- Seq(false, true)
        use2 <- Seq(false, true)
      } {
        withClue(s"ID=$idValid, EX=($exValid,$wen,$ready), uses=($use1,$use2): ") {
          source(c.io.idSource, idValid, 31, 31, use1, use2)
          producer(c.io.exProducer, exValid, 31, ready, wen)
          expectHazard(c, stall = idValid && exValid && wen && !ready && (use1 || use2))
        }
      }

      // 依赖解除后立即恢复推进，不能残留暂停或冲刷信号。
      source(c.io.idSource, true, 5, 6)
      producer(c.io.exProducer, true, 5, ready = false)
      expectHazard(c, stall = true)
      c.clock.step(1)
      producer(c.io.exProducer, true, 5, ready = true)
      expectHazard(c)
      c.clock.step(1)
      expectHazard(c)
    }
  }

  it should "arbitrate every redirect combination with and without a late dependency" in {
    simulate(new HazardUnit) { c =>
      source(c.io.idSource, true, 5, 6)
      // 使用不同且含高位的目标地址，检查仲裁及完整 32 位地址传递。
      for {
        (exTarget, memTarget) <- Seq(
          (BigInt("80000004", 16), BigInt("fffffffc", 16)),
          (BigInt(0), BigInt("80000000", 16)),
          (BigInt("fffffffc", 16), BigInt(0))
        )
        late <- Seq(false, true)
        exValid <- Seq(false, true)
        memValid <- Seq(false, true)
      } {
        withClue(s"late=$late, EX=($exValid,$exTarget), MEM=($memValid,$memTarget): ") {
          producer(c.io.exProducer, true, 5, ready = !late)
          c.io.exRedirect.valid.poke(exValid.B)
          c.io.exRedirect.target.poke(exTarget.U)
          c.io.memRedirect.valid.poke(memValid.B)
          c.io.memRedirect.target.poke(memTarget.U)
          val target = if (memValid) Some(memTarget) else if (exValid) Some(exTarget) else None
          expectHazard(c, stall = late && target.isEmpty, redirectTarget = target, flushExmem = memValid)
          c.clock.step(1)
          expectHazard(c, stall = late && target.isEmpty, redirectTarget = target, flushExmem = memValid)
          // 撤销请求后重新按数据依赖决定暂停，确认没有锁存旧重定向。
          c.io.exRedirect.valid.poke(false.B)
          c.io.memRedirect.valid.poke(false.B)
          expectHazard(c, stall = late)
        }
      }
    }
  }
}
