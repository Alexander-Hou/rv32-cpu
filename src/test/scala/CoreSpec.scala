package corespec

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec
import common.Consts._
import rv32cpu.Core
import scala.collection.mutable

class CoreSpec extends AnyFlatSpec with ChiselSim {
  private val nop = 0x13L
  private def addi(rd: Int, rs: Int, imm: Int): Long =
    ((imm.toLong & 0xfff) << 20) | (rs << 15) | (rd << 7) | 0x13
  private def add(rd: Int, rs1: Int, rs2: Int): Long =
    (rs2 << 20) | (rs1 << 15) | (rd << 7) | 0x33L
  private def lw(rd: Int, rs: Int, imm: Int = 0): Long =
    ((imm.toLong & 0xfff) << 20) | (rs << 15) | (2 << 12) | (rd << 7) | 0x03
  private def sw(rs2: Int, rs1: Int, imm: Int = 0): Long = {
    val offset = imm & 0xfff
    ((offset.toLong >> 5) << 25) | (rs2 << 20) | (rs1 << 15) | (2 << 12) | ((offset & 31) << 7) | 0x23
  }
  private def branch(rs1: Int, rs2: Int, imm: Int, funct3: Int = 0): Long = {
    val offset = imm & 0x1fff
    (((offset.toLong >> 12) & 1) << 31) | (((offset >> 5) & 63) << 25) |
      (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | (((offset >> 1) & 15) << 8) |
      (((offset >> 11) & 1) << 7) | 0x63
  }
  private def jal(rd: Int, imm: Int): Long = {
    val offset = imm & 0x1fffff
    (((offset.toLong >> 20) & 1) << 31) | (((offset >> 1) & 1023) << 21) |
      (((offset >> 11) & 1) << 20) | (((offset >> 12) & 255) << 12) | (rd << 7) | 0x6f
  }
  private def jalr(rd: Int, rs: Int, imm: Int = 0): Long =
    ((imm.toLong & 0xfff) << 20) | (rs << 15) | (rd << 7) | 0x67
  private def csr(rd: Int, addr: Int, source: Int, funct3: Int): Long =
    (addr.toLong << 20) | (source << 15) | (funct3 << 12) | (rd << 7) | 0x73
  private def program(insts: Long*): Map[Int, Long] = insts.zipWithIndex.map {
    case (inst, index) => index * 4 -> inst
  }.toMap

  // 按当前 PC 响应取指；数据端按字节模拟组合读、时钟沿写。
  // 不窥探 Core 内部信号，停顿和预测通过外部取指轨迹验证。
  private class Driver(c: Core, code: Map[Int, Long], initial: Map[Int, Long] = Map.empty) {
    val bytes = mutable.Map.empty[Int, Int].withDefaultValue(0)
    val fetches = mutable.ArrayBuffer.empty[Int]
    val writes = mutable.ArrayBuffer.empty[(Int, BigInt)]
    var cycles = 0
    initial.foreach { case (addr, data) =>
      for (i <- 0 until 4) bytes(addr + i) = ((data >>> (i * 8)) & 255).toInt
    }
    c.io.imem.inst.poke(nop.U)
    c.io.dmem.rdata.poke(0.U)
    c.reset.poke(true.B)
    c.clock.step(1)
    c.reset.poke(false.B)

    def word(addr: Int): BigInt = (0 until 4).foldLeft(BigInt(0)) {
      case (data, i) => data | (BigInt(bytes(addr + i)) << (i * 8))
    }
    def tick(): Unit = {
      val pc = c.io.imem.addr.peek().litValue.toInt
      fetches += pc
      c.io.imem.inst.poke(code.getOrElse(pc, nop).U(32.W))
      val addr = c.io.dmem.addr.peek().litValue.toInt
      c.io.dmem.rdata.poke(word(addr).U(32.W))
      val write = c.io.dmem.wen.peek().litValue == MEN_S.litValue
      val data = c.io.dmem.wdata.peek().litValue
      c.clock.step(1)
      if (write) {
        writes += ((addr, data))
        for (i <- 0 until 4) bytes(addr + i) = ((data >> (i * 8)) & 255).toInt
      }
      cycles += 1
    }
    def run(count: Int): Unit = for (_ <- 0 until count) tick()
  }

  "Core" should "C1 reset and advance the NOP pipeline without side effects" in {
    simulate(new Core) { c =>
      val d = new Driver(c, Map.empty)
      c.io.imem.addr.expect(START_ADDR)
      for (n <- 1 to 8) {
        d.tick()
        c.io.imem.addr.expect((n * 4).U)
        c.io.dmem.wen.expect(MEN_X)
        c.io.exit.expect(false.B)
      }
      assert(d.writes.isEmpty)
    }
  }

  it should "C2 preserve x0 and forward the newest value through MEM WB and ID bypass" in {
    simulate(new Core) { c =>
      val d = new Driver(c, program(
        addi(0, 0, 9), addi(3, 0, 5), addi(3, 3, 7), add(3, 3, 0),
        addi(1, 0, 10), addi(1, 0, 20), add(3, 1, 3),
        addi(2, 0, 3), nop, nop, add(3, 3, 2), jal(0, 0)
      ))
      d.run(6) // 第二条指令在第六个时钟沿写回。
      c.io.gp.expect(5.U)
      d.run(1)
      c.io.gp.expect(12.U)
      d.run(1)
      c.io.gp.expect(12.U)
      d.run(8)
      c.io.gp.expect(35.U)
      assert(d.fetches.take(12) == (0 to 44 by 4))
    }
  }

  it should "C3 predict taken branches and JAL and squash a false prediction including exit" in {
    simulate(new Core) { c =>
      val code = Map(
        0 -> addi(1, 0, 1), 4 -> branch(1, 0, 60),
        8 -> addi(3, 0, 7), 12 -> branch(1, 1, 8),
        16 -> sw(0, 0, 512), 20 -> jal(5, 8),
        24 -> addi(3, 0, 99), 28 -> add(3, 3, 5), 32 -> jal(0, 0),
        64 -> addi(3, 0, 99), 68 -> sw(0, 0, 512)
      )
      val d = new Driver(c, code)
      for (_ <- 0 until 20) { d.tick(); c.io.exit.expect(false.B) }
      assert(d.fetches.take(9) == Seq(0, 4, 64, 68, 8, 12, 20, 28, 32))
      c.io.gp.expect(31.U) // JAL 在 PC=20，链接地址为 24。
      assert(d.writes.isEmpty)
    }
  }

  it should "C4 resolve JALR with forwarded rs1 and preserve its link address" in {
    simulate(new Core) { c =>
      val d = new Driver(c, Map(
        0 -> addi(1, 0, 32), 4 -> jalr(3, 1, 5),
        8 -> sw(0, 0, 512), 12 -> addi(3, 0, 99), 36 -> jal(0, 0)
      ))
      d.run(12)
      assert(d.fetches.take(5) == Seq(0, 4, 8, 12, 36))
      c.io.gp.expect(8.U)
      assert(d.writes.isEmpty)
    }
  }

  it should "C5 interlock loads used by ALU stores branches and JALR for one cycle" in {
    simulate(new Core) { c =>
      val code = program(
        addi(1, 0, 512), addi(2, 0, 37), sw(2, 1),
        lw(4, 1), add(3, 4, 4), lw(5, 1), sw(5, 1, 4),
        lw(6, 1, 4), branch(6, 2, 8), addi(3, 0, 99),
        lw(7, 1, 8), jalr(0, 7, 1), sw(0, 1), addi(3, 0, 99)
      ) ++ Map(96 -> addi(3, 3, 1), 100 -> jal(0, 0))
      val d = new Driver(c, code, Map(520 -> 96L))
      d.run(32)
      c.io.gp.expect(75.U)
      assert(d.writes.toSeq == Seq((512, BigInt(37)), (516, BigInt(37))))
      assert(d.word(516) == 37)
      for (heldPc <- Seq(20, 28, 40, 48)) assert(d.fetches.count(_ == heldPc) == 2)
    }
  }

  it should "C6 read consecutive CSR updates and interlock the returned register value" in {
    simulate(new Core) { c =>
      val d = new Driver(c, program(
        addi(1, 0, 5), csr(0, 0x300, 1, 1), // csrrw: 5
        csr(2, 0x300, 2, 6),                // csrrsi: old=5, new=7
        addi(3, 2, 1),                      // CSR-rd-use，结果为 6
        csr(4, 0x300, 1, 7),                // csrrci: old=7, new=6
        csr(5, 0x300, 0, 2),                // csrrs: old=6
        add(3, 3, 5),                       // 12
        csr(6, 0xf14, 0, 2), add(3, 3, 6), // mhartid=0
        csr(0, 0x300, 3, 5),                // csrrwi: new=3
        csr(7, 0x300, 1, 2),                // csrrs: old=3, new=7
        csr(8, 0x300, 1, 3),                // csrrc: old=7, new=2
        csr(9, 0x300, 0, 2), add(3, 3, 9), // 14
        nop, jal(0, 0)
      ))
      d.run(30)
      c.io.gp.expect(14.U)
      for (heldPc <- Seq(16, 28, 36, 56)) assert(d.fetches.count(_ == heldPc) == 2)
    }
  }

  it should "C7 let MEM ECALL override a younger EX correction and squash CSR and store writes" in {
    simulate(new Core) { c =>
      val code = Map(
        0 -> csr(0, 0x300, 3, 5), 4 -> addi(1, 0, 128),
        8 -> csr(0, 0x305, 1, 1), 12 -> 0x73L, // 写 mtvec 后紧邻 ECALL。
        16 -> jalr(3, 0, 256), 20 -> csr(0, 0x300, 7, 5), 24 -> sw(0, 0, 512),
        128 -> csr(2, 0x342, 0, 2), 132 -> addi(3, 2, 0),
        136 -> csr(4, 0x300, 0, 2), 140 -> add(3, 3, 4), 144 -> jal(0, 0),
        256 -> addi(3, 0, 99), 260 -> jal(0, 0)
      )
      val d = new Driver(c, code)
      d.run(28)
      c.io.gp.expect(14.U) // mcause=11，错误路径不能把 CSR 的 3 改为 7。
      assert(d.fetches.contains(128) && !d.fetches.contains(256))
      assert(d.writes.isEmpty)
    }
  }

  it should "C8 handle negative branch offsets and correct the final loop iteration" in {
    simulate(new Core) { c =>
      val d = new Driver(c, program(
        addi(1, 0, 3), addi(3, 0, 0), addi(3, 3, 1),
        addi(1, 1, -1), branch(1, 0, -8, funct3 = 1), jal(0, 0)
      ))
      d.run(25)
      c.io.gp.expect(3.U)
      assert(d.fetches.take(14) == Seq(0, 4, 8, 12, 16, 8, 12, 16, 8, 12, 16, 8, 12, 20))
    }
  }

  it should "C9 avoid false dependencies on immediate fields unused sources and x0" in {
    simulate(new Core) { c =>
      val d = new Driver(c, program(
        lw(5, 0, 512), addi(3, 0, 5), // 立即数低五位看起来像 rs2=x5。
        lw(6, 0, 512), csr(0, 0x300, 6, 5), // zimm=6，不读取 x6。
        lw(0, 0, 512), addi(3, 3, 1),
        lw(7, 0, 512), 0x0003807fL, // 未识别指令的 rs1 位段为 7，也不应产生依赖。
        jal(0, 0)
      ), Map(512 -> 99L))
      d.run(16)
      c.io.gp.expect(6.U)
      assert(d.fetches.take(9) == (0 to 32 by 4))
      assert(d.writes.isEmpty)
    }
  }

  it should "C10 report exit only after the instruction at 0x44 writes back" in {
    simulate(new Core) { c =>
      val d = new Driver(c, Map(0 -> jal(0, 0x44), 0x44 -> addi(3, 0, 1), 0x48 -> jal(0, 0)))
      for (_ <- 0 until 5) { d.tick(); c.io.exit.expect(false.B) }
      d.tick()
      c.io.exit.expect(true.B)
      c.io.gp.expect(1.U)
      d.tick()
      c.io.exit.expect(false.B) // 不是粘滞停止标志。
    }
  }
}
