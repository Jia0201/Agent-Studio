# Agent Studio 设计来源与 SHA-256 清单

**后续修订说明（2026-09-22）：** 仓库副本IMPLEMENTATION-ENTRY.md与AGENT-START-PROMPTS.md已追加最新[底座纠偏入口](AGENTSCOPE-CORE-CORRECTION.md)。下方SHA-256保留为最初导入快照证据，不再代表这些文件当前内容；禁止用旧清单宣称当前副本仍全部逐字节一致。新修改应随代码版本管理，不改写历史哈希掩盖变更。

采集日期：2026-09-22。43 个源文件逐字节核对；既有建设包 30 个副本一致，新增 R2 UI 副本 13 个。无覆盖不同内容的既有文件。

业务规则以 `design-v0.3-20260921/IMPLEMENTATION-ENTRY.md` 与修正文档为准；视觉与交互以 `ui-r2-20260922/index.html`、`DESIGN-SYSTEM.md`、`INTERACTION-FLOWS.md` 为准。`prototype.html` 只保留作为来源档案，不能混用其样式。原型及其 QA 报告均不构成产品运行或测试通过证据。

副本用于版本化交接，尚未提交 Git；复制不代表已实施对应业务。`R2` 中旧记忆后端说明由建设合同的 MySQL/MinIO 方案覆盖。

| 仓库副本 | SHA-256 | 原始路径 |
|---|---|---|
| `docs/agent-studio/design-v0.3-20260921/AGENT-START-PROMPTS.md` | `1374441b409ff15e5b453039ff9c30e702859b803b595f1b06884505a1ca434c` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/AGENT-START-PROMPTS.md` |
| `docs/agent-studio/design-v0.3-20260921/ARCHITECTURE.md` | `cfbe32fc2c35884213bde72bd2dc3fcbdc98f5a6dcab5e380f9710e17313c5c2` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/ARCHITECTURE.md` |
| `docs/agent-studio/design-v0.3-20260921/FOUNDATION.md` | `2ae589eef58fa38ad018bea86eddae1483d453d35b558481172031a816a5e015` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/FOUNDATION.md` |
| `docs/agent-studio/design-v0.3-20260921/IMPLEMENTATION-CORRECTIONS.md` | `fe14f0f029405791f7f49e7fcdadc7cb70e02d60fd0e03e2459751bf1f2fc241` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/IMPLEMENTATION-CORRECTIONS.md` |
| `docs/agent-studio/design-v0.3-20260921/IMPLEMENTATION-ENTRY.md` | `62d9bfa8708328a77094fd4daeff92565fb55b6bf45361f1cf20ba8c651d538c` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/IMPLEMENTATION-ENTRY.md` |
| `docs/agent-studio/design-v0.3-20260921/METADATA.md` | `a97b120b03ad77804277e8b9e6f1bae3fd9c4043422e57be3e307a10628bc171` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/METADATA.md` |
| `docs/agent-studio/design-v0.3-20260921/PRD.md` | `fae8db3f6772942228873e294ea21d8eb8680f2af35dfeb07cd547afadae8992` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/PRD.md` |
| `docs/agent-studio/design-v0.3-20260921/README.md` | `3ea26c1942fda676505a57dbed2c55bf2b8ef2ac0897be2f1c656c8aaa79613d` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/README.md` |
| `docs/agent-studio/design-v0.3-20260921/REVIEW.md` | `8af222dc05087610d3ce7890f7b00b625aae1b5a12f64ed4f9191bc6c6429f74` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/REVIEW.md` |
| `docs/agent-studio/design-v0.3-20260921/TRACEABILITY.md` | `d2c3ccba2f66ae2a52eca4caf428514a5caa002eb196fb572c6e700c92ae23ee` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/TRACEABILITY.md` |
| `docs/agent-studio/design-v0.3-20260921/WORK-PACKAGES.md` | `773dbe0e2484c3797518714cd8e9a36b116a42388afdc7ad0fb498d1a57b5af5` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/WORK-PACKAGES.md` |
| `docs/agent-studio/design-v0.3-20260921/architecture-gallery.html` | `a025acc94541bdbdfa3e7a11542e2e2100925270c068fc61eaa2cd8fae0f226f` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/architecture-gallery.html` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A01-system-context.dot` | `c4422fb33b9aa074ad69c7efb589a5a699263f9650d7fb637fc49be0162a6470` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A01-system-context.dot` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A01-system-context.svg` | `90ea8df224df242c1307c5f935de10787e786fb292e37f9e44c900470cb7b0b6` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A01-system-context.svg` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A02-containers.dot` | `10a4816db43fdae1f5754b9ee7266013c57daa34f49bf2b93716cf186cc4b68d` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A02-containers.dot` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A02-containers.svg` | `b1746f61247b225eef76747fc587ab362d163f4aa78dfaf15c2b8dd72ae0b9db` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A02-containers.svg` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A03-multi-agent.dot` | `8678deecddba5fff17656ba1c6d75f0b8f8b3aee4c2bcd48f657dff946ab19d1` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A03-multi-agent.dot` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A03-multi-agent.svg` | `e7de3ad7dd06e660cd061710065d59c8f424f6b80547f58252b9513c90059135` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A03-multi-agent.svg` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A04-context-memory.dot` | `0872468960b9c23d584dbe05fe44f8ba94ceaf9aba5aa3dc33f3d5693a22aee4` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A04-context-memory.dot` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A04-context-memory.svg` | `e86a4f79d1ba83eb0dc185875ae1a0588f7aa9f4ef0d3bede4c35a0db584f0c9` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A04-context-memory.svg` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A05-observability.dot` | `8585dac50f54d9c4f8f777a9a4124c10e520006a78d4a72fff9e6c43ee63df79` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A05-observability.dot` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A05-observability.svg` | `e657575270f296a4f97b6457e519309d91f465d4d5727f8b2064a53d90ce2b77` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A05-observability.svg` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A06-data-model.dot` | `9cf6c52abc9afa65b4dc90d6a5e55f4e4ffd5b5601d21fd2cc4796ed756fec79` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A06-data-model.dot` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A06-data-model.svg` | `8943c49624d8cd3784dff0df48c44640c9dc0d2dc9c3777c32940489f2a1d2f2` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A06-data-model.svg` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A07-docker.dot` | `fe93668c3b781aff9100a1c30f5d5ec17476e4179a1e0125bf247a5119b8b044` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A07-docker.dot` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A07-docker.svg` | `985ae972192c2cfdc598acc5f95ba9dab7994f88d74b2ebc8c1c5216a81f1654` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A07-docker.svg` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A08-lifecycle.dot` | `3fd82952c4b0a244bf2e702d86eae41b805128bb53f287f80f1d1df2cfde4d97` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A08-lifecycle.dot` |
| `docs/agent-studio/design-v0.3-20260921/diagrams/A08-lifecycle.svg` | `37837a4661b2898b897342bde7a808f4cbc01d6e5f9f6aac8da5ce41f7b4a0a9` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/diagrams/A08-lifecycle.svg` |
| `docs/agent-studio/design-v0.3-20260921/prototype-canva.html` | `bd50189ff84a4794012934193570ae8a5984bb4c0ca58572b590d5281cb8bda3` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/prototype-canva.html` |
| `docs/agent-studio/design-v0.3-20260921/render-diagrams.cjs` | `d0767bfabfba55f420c058c61bb6e28f8cc38ce621da40c4c4f13550ab3dd9d5` | `/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/render-diagrams.cjs` |
| `docs/agent-studio/ui-r2-20260922/Agent-Studio-R2-Screens.pdf` | `503db4288be67f272fdacde6360d11c3f204288ffa31f2748276d070b2c71c86` | `/Users/ahs/Desktop/UI页面/Agent-Studio-R2-Screens.pdf` |
| `docs/agent-studio/ui-r2-20260922/Agent-Studio-R2-States.pdf` | `c15ded097ba2a631c4735e999af1a10625b0548af3ad156163c639cf124a40bb` | `/Users/ahs/Desktop/UI页面/Agent-Studio-R2-States.pdf` |
| `docs/agent-studio/ui-r2-20260922/CHANGELOG.md` | `f5407185765f8a4a5ab2cabff3c7469c6ba89e3e9a30a8e0dad0265a2790974b` | `/Users/ahs/Desktop/UI页面/CHANGELOG.md` |
| `docs/agent-studio/ui-r2-20260922/CHANGES.md` | `725da7e5f6d97a63a1f7f0530782dc03ccd7fef096267d64f85d6a29004e71c7` | `/Users/ahs/Desktop/UI页面/CHANGES.md` |
| `docs/agent-studio/ui-r2-20260922/DESIGN-SYSTEM.md` | `b24449c6d08f7483e2f9ad7b74ea15cf7a2eef5b21c9e2e543cea2e964b39302` | `/Users/ahs/Desktop/UI页面/DESIGN-SYSTEM.md` |
| `docs/agent-studio/ui-r2-20260922/INTERACTION-FLOWS.md` | `db2f01a055e95d2465143d0a269c6443009a610219837edf7cf3e10c59ea93cd` | `/Users/ahs/Desktop/UI页面/INTERACTION-FLOWS.md` |
| `docs/agent-studio/ui-r2-20260922/QA-REPORT.md` | `6abfc628b7698a2e2d23b298c5e8bd0c422fb6524e1f30fa536b9e96b5041f9f` | `/Users/ahs/Desktop/UI页面/QA-REPORT.md` |
| `docs/agent-studio/ui-r2-20260922/ai-studio-logo-transparent-corrected.svg` | `706e46653d7239bc5f5531bf5309f08abfd5b1395735b9d806794bcfd5bf74ad` | `/Users/ahs/Desktop/UI页面/ai-studio-logo-transparent-corrected.svg` |
| `docs/agent-studio/ui-r2-20260922/ai-studio-logo-white-corrected.svg` | `4a0365b9b4b3773b298fd2b93e816d66be70c574b9c87f9571e8f245faf4cf7f` | `/Users/ahs/Desktop/UI页面/ai-studio-logo-white-corrected.svg` |
| `docs/agent-studio/ui-r2-20260922/components.html` | `bd9c74458d4dacd341f950d8800203b152ea25e4b934e6885e25d9e6724a9fb0` | `/Users/ahs/Desktop/UI页面/components.html` |
| `docs/agent-studio/ui-r2-20260922/index.html` | `0d030cefda7c2f5508c2f4348534f6e55c1cbf5fe8d5ed5e0613f68d7098b950` | `/Users/ahs/Desktop/UI页面/index.html` |
| `docs/agent-studio/ui-r2-20260922/overview.png` | `2e5b0ddfc84be79d08db83e584563741425758a9f6d1e3b3a40bf4d10cec40a4` | `/Users/ahs/Desktop/UI页面/overview.png` |
| `docs/agent-studio/ui-r2-20260922/prototype.html` | `f837453c5e90ebb90a2598eb321ca85187a95c99247042d51c6050da1f6490d4` | `/Users/ahs/Desktop/UI页面/prototype.html` |
