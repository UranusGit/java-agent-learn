# 学习科学调研笔记——学习框架草稿的方法论依据

本文档是 skill 设计决策的证据底稿。用途：① 写草稿文档时若遇到模板未覆盖的情境，回到这里的原理做决策；② 向用户解释「为什么骨架长这样」时引用。每条原理给出：文献出处 → 核心发现 → 对草稿文档的具体落点。

（调研完成于 2026-10-11，基于公开文献检索。）

---

## 原理 1：先行组织者（Advance Organizer）

**出处**：Ausubel, D. P. (1960). The use of advance organizers in the learning and retention of meaningful verbal material. *Journal of Educational Psychology*, 51(5), 267–272；Ausubel (1962). A subsumption theory of meaningful verbal learning and retention. *Journal of General Psychology*, 66, 213–224。

**核心发现**：
- 「影响学习最重要的单一因素，是学习者已经知道了什么。探明这一点并据此施教。」——Ausubel
- 学习新材料**之前**先呈现一个更抽象、覆盖面更广的引导性框架（organizer），能把新知识「挂靠」（subsumption，同化）到已有认知结构上，显著提升有意义学习与保持效果。
- 意义学习 vs 机械学习的分界：新材料与已有认知框架建立「非任意的、实质性的」联系 = 意义学习；建立不起来就滑向机械背诵。
- 组织者的形态可以是说明性（expository）也可以是图形化（graphic organizer）。

**对骨架的落点**：
- 文档开头先**介绍学习对象本身**（文件夹讲什么、内部怎么分工），紧接着给**样例全景**（图形化组织者：架构图 + 时序图）——全景不是装饰，是让后续每章都能「挂得上去」的锚。
- 「学习者已经知道什么」是设计说明深浅与子标题粒度的第一输入——在对话里问清即可，不落进文档。
- 章节顺序按依赖排列：保证学到任何一章时，它的挂靠点（前序章节）已经在用户脑中。

## 原理 2：学习技巧的效用分级（问题为什么是骨架的核心）

**出处**：Dunlosky, J., Rawson, K. A., Marsh, E. J., Nathan, M. J., & Willingham, D. T. (2013). Improving students' learning with effective learning techniques: Promising directions from cognitive and educational psychology. *Psychological Science in the Public Interest*, 14(1), 4–58.（引用 6000+，教育心理学最有影响力的综述之一；全文 PDF：http://psych.colorado.edu/~kimlab/dunloskyetal2013.pdf ；通俗版：https://www.aft.org/sites/default/files/periodicals/dunlosky.pdf）

**核心发现**（十种常用学习技巧的效用评级）：

| 效用 | 技巧 | 备注 |
|---|---|---|
| 高 | 检索练习 / 自测（practice testing） | 跨年龄、跨材料、跨任务稳定有效 |
| 高 | 间隔练习（distributed practice） | 多次分散接触 > 一次集中 |
| 中 | 精细询问（elaborative interrogation） | 追问「为什么这成立」；需一定领域知识基础 |
| 中 | 自我解释（self-explanation） | 向自己解释新知识与已知的关系 |
| 中 | 交错练习（interleaved practice） | 混合不同类型的问题 |
| 低 | 摘要（summarization） | 单独使用时收益不稳定 |
| 低 | 划线/高亮、关键词记忆术、想象、重复阅读 | 最常用的技巧恰恰最低效 |

**对骨架的落点**：
- 高效用技巧里能**结构化进文档的只有「生成」**（用户在子标题下补写的理解）；检索练习与精细询问以**轻量纪律**存在——补充时「先凭记忆写、再翻资料核对」。不设问题清单、自测、动手锚、「待补充」空槽等练习组件（用户明确裁定：框架是子标题 + 简易说明的导读，不是练习册）。
- 低效用技巧的警示反向成立：简易说明不能写成「供摘抄的浓缩内容」——说明是导游（讲什么、为什么值得关心、张力在哪），不是替代学习的摘要。

## 原理 3：生成效应与自我解释（为什么补充必须由用户完成）

**出处**：生成效应——Slamecka & Graf (1978). The generation effect: Delineation of a phenomenon. *Journal of Experimental Psychology: Human Learning and Memory*, 4(6), 592–604。自我解释——Chi, M. T. H., et al. (1994). Eliciting self-explanations improves understanding. *Cognitive Science*, 18(3), 439–477。

**核心发现**：
- 自己生成的内容（补全、造句、推答案）比被动阅读同样内容记得更牢、迁移更好。
- 向自己（或他人）解释「为什么这样」「这和我知道的 X 有什么关系」，能显著提升理解深度与迁移能力；讲不出来的地方恰恰是没懂的地方。

**对骨架的落点**：
- 补充纪律（先凭记忆写、再翻资料核对——顺序反了（边翻边抄）生成效应就没了）由**交付简报**向用户说明，不写进文档（用户裁定文档内零使用说明）。
- 每个**子标题**是生成的挂靠点：用户在对应子标题下补的是「你自己的话讲出的理解」，不是资料摘抄——所以「待补充」空槽、括号提示这类显式标记一律不用，子标题 + 简易说明就是全部形态。
- 对话中的 Claude 只回答与追问，不代填——代填 = 用户失去生成机会。（用户口述、Claude 代笔整理是允许的：生成发生在口述里。）

## 原理 4：脚手架与责任逐步释放（为什么提示密度要递减）

**出处**：Vygotsky 的最近发展区（ZPD）理论；Wood, D., Bruner, J. S., & Ross, G. (1976). The role of tutoring in problem solving. *Journal of Child Psychology and Psychiatry*, 17(2), 89–100（「scaffolding」一词的出处）。教学模型化：「gradual release of responsibility」（我做→我们做→你做）。综述可读：https://www.simplypsychology.org/zone-of-proximal-development.html

**核心发现**：
- ZPD：学习者「独立能做的」与「借助帮助能做的」之间的区间才是有效学习区间——低于它浪费时间，高于它产生挫败。
- 脚手架 = 在 ZPD 内提供的**临时、可调**支持；随能力增长**逐步撤除**（「我做→我们做→你做」）。

**对骨架的落点**：
- ZPD 在本 skill 的体现是**水平问询**：先问清用户水平，再决定简易说明的深浅与子标题的粒度（操作面见原理 5 落点）。早期版本的「提示密度沿章节递减」「待补充空槽」机制均已按用户裁定移除。
- 交付简报必须声明按什么水平搭的（原理 5 的操作面）。

## 原理 5：认知负荷、样例效应与专家反转（为什么支架量要对水平敏感）

**出处**：Sweller, J. (1988). Cognitive load during problem solving. *Cognitive Science*, 12(2), 257–285；worked example effect 与 expertise reversal effect——Kalyuga, S., Ayres, P., Chandler, P., & Sweller, J. (2003). The expertise reversal effect. *Educational Psychologist*, 38(1), 23–31。综述：https://en.wikipedia.org/wiki/Worked-example_effect ；https://education.nsw.gov.au（认知负荷理论专题）

**核心发现**：
- 工作记忆容量有限；对新手，**完整样例**（worked example）比「直接解决问题」学习更快——盲目摸索烧掉的认知负荷挤占了学习本身。
- **专家反转效应**：对新手有效的支架（详细样例、逐步指导），对已入门者会变成冗余负荷，反而降低学习效果。支架设计必须随专长水平自适应。

**对骨架的落点**：
- **样例全景**（一条贯穿样例 + 架构图 + 时序图）= 样例效应的落点：用户先把「整个领域怎么运转」作为完整实例装进脑子，再进各章细节——比从抽象概念列表入手省得多负荷。
- 简易说明的深浅与子标题的粒度必须先问水平（第 1 步的输入）——给新手和给有经验者的骨架差别在说明密度与子标题粗细，不在结构。
- 水平假设在交付简报里显式声明——用户一句话就能让骨架调密或调疏。

## 原理 6：检索练习与图的关系（为什么图要「凭记忆画」）

**出处**：Karpicke, J. D., & Blunt, R. E. (2011). Retrieval practice produces more learning than elaborative studying with concept mapping. *Science*, 331(6018), 772–775.（https://www.semanticscholar.org/paper/2254437 ；后续：Lechuga et al. (2024, Frontiers in Psychology) 证明「先检索、后凭记忆画图」可兼得两者收益）

**核心发现**：
- 自由回忆练习的增益**大于**精细式的概念图制作（含推理/迁移题）——画图本身不是学习保证，「从记忆里取」才是。
- 2024 年跟进研究：**先检索、后凭记忆落图**（retrieval-based concept mapping）能兼得两条路径的收益。

**对骨架的落点**：
- 样例全景（架构图 + 时序图）只承载结构与过程的骨架，不承载机制细节——细节让用户在补充各章时自己消化。
- 回访形式：每章学完回看时序图，问自己「这一步现在能讲清了吗」——不设独立复盘节（用户裁定：草稿只搭框架）。

## 原理 7（补充）：经典学习框架的融合来源

骨架的构件同时借形于三个经典框架（均有实证支持但各有侧重，故取长融合而非单选）：

| 框架 | 出处 | 取了什么 |
|---|---|---|
| SQ3R（Survey-Question-Read-Recite-Review） | Robinson, F. P. (1946)；Harvard ARC 说明：https://academicresourcecenter.harvard.edu | 「Survey 先浏览」——简易说明与样例全景就是 Survey 层，先装全景再深入 |
| Cornell 笔记法 | Pauk, W., *How to Study in College*；York 大学好指南：https://subjectguides.york.ac.uk/note-taking | 「笔记与线索分离」——简易说明与用户的补充内容分离，回看时遮住补充只读说明 |
| KWL 表（Know-Want-Learned） | Ogle, D. M. (1986). K-W-L: A teaching model that develops active reading of expository text. *The Reading Teacher*, 39(6), 564–570 | 开头先激活：文件夹介绍 + 「你已知什么」的水平问询（在对话里问，不落文档） |

## 原理 8（补充）：程序员学习的领域特化证据

技术主题的骨架（样例全景、代码走读类预留主题）另有软件工程领域的实证支撑：

- **程序理解占开发者时间的一半以上**；开发者对新代码库采用「自顶向下（先建概念模型）」与「自底向上（先读代码）」混合、且偏机会主义的策略。→ 样例全景先建 top-down 模型（架构图 + 时序图），各章子标题与简易说明供给 bottom-up 的入口。
- **新人 onboarding 实证**（Ju, Microsoft 对 32 名开发者 + 15 名经理的访谈研究；Gregory et al. (2020) 敏捷团队 onboarding 研究；Santos et al. 系统综述 https://arxiv.org/abs/2408.15989）：最有效的 onboarding 手段是**导师制 + 任务式学习 + 好文档**。→ 本 skill 的对话补充循环对应「导师制」，样例全景与简易说明对应「好文档」。
- 实践共识（Stack Overflow Blog: How to interrogate unfamiliar code）：读两遍、看代码被谁使用、读测试。→ 子标题的划分可参考「它被谁使用」这类结构性视角。

## 原理 9：信息差与好奇缺口（为什么简易说明要带思考钩子）

**出处**：Loewenstein, G. (1994). The psychology of curiosity: A review and reinterpretation. *Psychological Bulletin*, 116(1), 75–98.

**核心发现**：好奇产生于「已知的」与「想知的」之间的信息差（information gap）——对一件事知晓一点，反而比一无所知更好奇；恰当指出「这里有个缺口」能驱动人主动去补齐。

**对骨架的落点**：
- 每个子节的简易说明在收尾处点一个**张力/反直觉处**，只点缺口、不给答案；**钩子一律陈述句、不用问句**（用户明确裁定）——问句把张力变成考题，陈述句把张力留在叙述里。
- 钩子嵌在简易说明里，不设独立的问题清单——问题轰炸会把「想知道」变成「被考」（用户明确裁定不要一堆问题）。

---

## 一页决策卡（写骨架时对照）

| 骨架构件 | 依据原理 | 一句话判据 |
|---|---|---|
| 开头的文件夹介绍 | 原理 1 | 先知道「这是什么」，再进单章 |
| 样例全景（架构图 + 时序图） | 原理 1、5 | 完整实例先装进脑子，细节后填 |
| 子标题 + 简易说明（含思考钩子） | 原理 1、9 | 子标题即知识点与挂靠点；说明是导游不是目录 |
| 水平问询（对话里问，不落文档） | 原理 1、5 | 说明深浅与子标题粒度的第一输入 |
| 补充发生在子标题下（无空槽标记） | 原理 2、3 | 补的是自己的理解，不是摘抄 |
| 补充由用户完成、Claude 不代填 | 原理 3 | 代填 = 没收生成机会 |
