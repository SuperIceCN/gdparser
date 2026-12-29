# GDScript 属性 getter / setter：保留访问器 AST 的实施计划

**状态：P0–P4 已完成，双人复审通过。** 下文的旧行为和行号指 GDParser 0.8.0 基线（`ab94917`），实施结果以第 6 节为准。以下
`ast/`、`gdscript/`、`serialize/` 分别相对于 `src/main/java/dev/superice/gdparser/frontend/`，同名测试位于 `src/test/java/`
的对应包。

目标是让调用者从 `GdScriptParserFacade.parse` 或 `parseStrict` 返回的 `VariableDeclaration`
直接读出访问器，按书写顺序取得方法引用，或取得形参和可遍历的语句体。**不重新解析源码，不把访问器追加为类成员，也不把它塞进变量初始化器。**

## 1. 先定位信息丢失的位置

现状不是 tokenizer 跳过了整段文本。`doc/godot-java-parser-implementation.md` §3 明确记载只消费语法。下列两例通过当前
facade 实测均为零诊断，后继变量都在，`parseStrict` 成功本身不能证明访问器得到了保留。

**A，方法引用：**

```gdscript
var x: int: get = a, set = b
var y = 2
```

**B，先写 setter，使用单行语句体：**

```gdscript
var p:
	set(v): p = v
	get(): return p
var after = 1
```

| 输入（LF、每级一个 tab） | 当前结果                                                                           | 实施后必须额外满足                                                                                             |
|-----------------|--------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------|
| A               | `x` 范围 `[0,28)`，唯一子节点是 `TypeRef("int")`，`value == null`；紧凑 S-expression 也没有方法名 | 两个引用分别占 `[12,19)`、`[21,28)`；目标 `a`、`b` 分别占 `[18,19)`、`[27,28)`。`y` 从字节 29 开始                          |
| B               | `p` 范围 `[0,38)`，`getChildren()` 为空                                             | SET `[8,21)`，`v` `[12,13)`，体 `[16,21)` 内有赋值；GET `[23,38)`，体 `[30,38)` 内有 `return p`。`after` 从字节 39 开始 |

### 1.1 现有调用链

1. `GdScriptParser.java:4236–4245,5606–5612,7701–7839`：类成员允许属性，局部变量不允许。`parseVariable`
   有三条属性返回路径：无类型后换行、无类型后同行 `get/set`、显式类型或初始化器后再遇 `:`
   。前两条分别构造变量，第三条还绑定类型和初始化器帧，不能只改最后一个构造点。
2. `:7841–8050`：`parseProperty` 处理缩进、分隔、重复、混写和尾部。`getterUsed` / `setterUsed` 在读头**之前**置位，
   `lockedReferenceForm` 在首个完整头**之后**锁定。`PropertyParseResult` 只有结束偏移、尾部帧、恢复注解。
3. `:8154–8252`：`parsePropertyAccessor` 消费引用标识符或形参后只返回 `endByte` 和 `completeHeader`。`parseIsolatedSuite`
   已经拿到 `Block`，但只取其范围；它同时给 `:8063–8152` 的拒绝项排空逻辑使用。直接把所有 `Block` 挂回变量会错误地公开重复项。
4. `ast/VariableDeclaration.java:17–51` 只有 `type`、`value`、`recoveryAnnotations` 三组子节点。
   `RecoveryTransactionTracker.java:675–709` 按最终树中对象身份优先找存活宿主，才走授权回退。新增一条树边，会改变某些体内诊断的归属，不仅是打印结果变化。

### 1.2 语法依据及范围

按 `doc/architecture-overview.md` §7，使用仓库固定的 Godot 源码，不跟随上游浮动版本。`vendor/godot/COMMIT_SHA`
对应 [Godot 解析器基线](https://github.com/godotengine/godot/blob/c016f22009aa773f0b2e6fce72baec168746491f/modules/gdscript/gdscript_parser.cpp#L1241-L1480)
；本次为源码对照，不是运行 Godot 引擎所得。

| 基线位置                                                   | 要保留的规则                                                                                                                       |
|--------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------|
| `vendor/godot/gdscript_parser.cpp:1241–1305,2076–2079` | 仅成员 `var`，含脚本级、嵌套类和 `static var`；保留 `var p:`、`var p: T:`、`var p = expr:`、`var p := expr:` 等入口。`get`、`set` 是上下文中的标识符，不新增全局关键字 |
| 同文件 `:1307–1387`                                       | 可只有任一方向，也可两个方向任意顺序。引用形式为 `get = name` / `set = name`，逗号分隔；可在声明同行或缩进列表中。同行列表不能跨硬换行，显式续行除外。代码形式必须在属性缩进块中，不混写                   |
| 同文件 `:1389–1480`，`gdscript_parser.h:1288–1318`         | 代码形式 `get:` / `get():` / `set(name):`，冒号后复用普通单行或多行 suite。setter 恰好一个裸标识符；方法引用也是裸标识符。只保留源码结构，不复制引擎合成的函数名、符号表和类型推导             |

不移植 Godot 固定两次循环或其对坏项的提前退出。遵循 `doc/gdparser-0.7.1-issues-fix-plan.md` 的 I2–I5、R3.3 和归档
`doc/archive/gdparser-0.7.1-issues-fix-plan-stage1-6-archive.md` §6.1：继续排空多余项，保住独立错误和健康兄弟。
**不借此重写现有合法性判定**，例如缩进引用尾逗号继续执行现有非法输入测试。局部 `var`、`const`、`obj.prop` 的
`AttributePropertyStep`、旧式 `setget` 不扩展；不检查目标方法是否存在、签名匹配、读写递归、返回值类型或运行时行为。

## 2. 拟定公开契约

### 2.1 单一所有者，按源码顺序保存

| 所在文件 / 类型                            | 拟定结构与约束                                                                                                                                                                 | `getChildren()`                                                                          |
|--------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------|
| `ast/PropertyAccessor.java`          | `sealed interface PropertyAccessor extends Node`，只允许下列两个 record；定义 `Kind { GET, SET }` 和 `kind()`。是变量的组成部分，不是 `Statement` 或 `Expression`                                | 由具体记录实现                                                                                  |
| `ast/PropertyReferenceAccessor.java` | 组件依次为 `Kind kind, IdentifierExpression target, Range range`。目标用已有标识符节点，带精确范围；不是调用，也不解析为任意表达式                                                                            | 只有 `target`                                                                              |
| `ast/PropertyBlockAccessor.java`     | 组件依次为 `Kind kind, @Nullable Parameter parameter, Block body, Range range`。GET 无参数，`get` 和 `get()` 归一，原拼写可从源码范围取得；SET 的参数只有名称和范围，`type/defaultValue` 为空，`variadic=false` | 非空参数在前，`body` 在后                                                                         |
| `ast/VariableDeclaration.java`       | 在现有八组件后追加 `List<PropertyAccessor> accessors`，`List.copyOf` 冻结；解析产物为 0–2 项，每方向至多一项，按输入顺序，不另存 getter/setter 镜像。`isStatic` 只取自变量，不复制到子节点                                   | 非空 `type`、`value` 在前，再按起点稳定归并 `recoveryAnnotations` 与 `accessors`，同起点按组件声明顺序。只返回不可变直接子节点 |

保留原七参和八参构造器，委托新规范构造器并传空访问器列表；原恢复注解空值处理不变。普通变量、局部变量和常量返回空列表。空列表表示没有
**可发布**的访问器，不区分未写属性、头全坏、旧数据不曾存储，错误判定请读诊断。`sourceNodeType`、推断类型标记（含 `: =`
内部空白）、初始化器和外层注解均保留原义。

构造器只检查新节点必要的非空和 GET/SET 参数形状，不在 record 中再跑一套语法检查。兼容边界：保留旧构造调用和已有访问方法，不承诺
record 解构模式、反射组件数、`equals`/`toString` 结果不变；外部对 `Node` 的穷举分支需要适配。已有业务若遍历整棵树，需区分类成员和访问器体内的局部变量。

### 2.2 发布与排空是两个判定

`parse` 的容错目标是保留完整头及其已有内容，而不是要求整条声明零错误。`parseStrict` 仍在首个 ERROR 抛出
`IllegalStateException`。

| 条件                                                 | 是否发布           | 仍须做的事                                                                               |
|----------------------------------------------------|----------------|-------------------------------------------------------------------------------------|
| 未被拒绝的 `get/set = IDENTIFIER`                       | 发布引用，止于标识符末端   | 后续非法尾巴由原有列表或 `statement.trailing` 处理。`get = foo()` 至多有 `foo` 前缀，不把 `()` 纳入引用，严格解析失败 |
| 位于属性缩进块，GET 或 SET 头完整                              | 发布代码节点，即使体内有错  | 保留已有 `Block`、恢复语句、错误表达式；缺缩进体保留解析器给出的空块和错误。不得用“有诊断即丢弃整个属性”                           |
| 头缺目标、参数、必要括号或冒号，或 `var p: get: return 1` 这类未缩进代码形式 | 不发布            | 继续原有消费、报错和状态恢复，不造空名或假参数；`completeHeader` 仍只表示头的语法完成度，不能当作唯一发布开关                     |
| 未知、重复或与已锁定形式不符                                     | 不发布，不替换已接纳项    | 沿用 `drainUnexpectedPropertyAccessor`，重复优先于风格错；每坏项一个主诊断，不抑制独立的体内错误                   |
| 分隔符错误但两头独立可识别                                      | 保留已被现有循环分别接纳的项 | 不用新前瞻找回已被同步丢弃的 token，缺逗号和尾逗号照常报错                                                    |

**不要从结果列表反推状态。** 已验证 `var p:\n\tget =\n\tset(v):\n\t\tpass\nvar ok=1\n` 只报缺 getter 目标，应发布 SET；换成
`get =`、`get = foo,`、`set = s` 三行时当前还会报重复 getter，第二个 GET 不发布，SET 仍发布。前者证明残头不锁风格，后者证明同方向已占位。被判错风格而排空的首个
SET 则不占 SET 位，后续合法 SET 可存活。

## 3. 分步实施与阶段出口

### P0. 固定独立基线

1. 在现有 `GdScriptParserTest`、`GdScriptParserCorpusTest` 定位两项 `...IsConsumed` 和
   `propertyConsumptionParsesWithoutErrors`。保留原类型、范围、消息与兄弟断言。先用 A、B 和真实样本记录当前子树/诊断，再在引入新
   API 时加正向结构断言，确认未接线时失败原因是空列表。
2. 用当前版本生成无访问器变量和非空 `recoveryAnnotations` 的旧 compact 文本样例，固定在 `AstSexprSerdeTest`
   中。不要用改后的写端动态生成唯一的老格式预期。直接复用 `src/test/resources/gdscript/Sample2.gd:7`、
   `Sample9_Properties.gd:11–167`，不向锁定 13 个文件的 corpus 目录随手加夹具。
3. 记录第 4 节错误输入的完整诊断序列、字节范围、宿主身份和后继成员。以同一语句放进普通函数体作归属对照，用重复访问器体作丢弃对照。

**出口：** 第 5 节基线命令通过；A、B 均能证明信息丢失，而不是把现有零诊断当成功。新功能断言按 P1–P3 接线顺序转绿，不提交暂时禁用的测试。

### P1. 先闭合 AST、遍历和序列化

1. 按 §2.1 修改 `Node.permits`，新增一个接口、两个 record，扩展 `VariableDeclaration`。在 `ASTNodeHandler` 增加两个具体类型的
   default 回调，默认委托 `handleNode`；同步 `ASTWalker.dispatch` 穷举分派。不新增语句分支或模块导出。
2. 更新 `NodeChildrenTest.sampleNodeType` 对 `PropertyAccessor` 的样本；反射构造 `PropertyBlockAccessor` 时显式给出合法的
   GET 空参数或 SET 非空参数，不能让通用的首枚举值配任意非空参数。保留全节点枚举测试，另以不同起点手工断言交错归并。
   `ASTWalkerTest` 验证前序、专用/通用回调、在第一个访问器上 `SKIP_CHILDREN` 不跳过第二个；`AstCollectionFreezeTest`
   验证原列表后续变化和返回列表写操作。
3. `AstSexprSchema` 注册两个具体 record；沿用现有 enum 和接口多态解码。`AstSexprSerializer` 的 compact 和 pretty
   共用空列表省略规则，仅对变量的 `accessors`、`recoveryAnnotations` 生效。
   `AstSexprDeserializer.defaultValueForMissingComponent` 对缺失的 `accessors` 返回空列表。不要放松未知字段、错误类型或重复字段校验，不序列化诊断和
   `RecoveryLink`。
4. 在 `AstSexprSerdeTest` 用手工树覆盖 `property-reference-accessor`、`property-block-accessor`
   两种标签、反序、单项和空列表。完整格式往返相等、再次序列化文本稳定；`PrettyMode.OMIT_RANGE`
   只要求范围归零后结构和各列表顺序正确，不承诺恢复两列表间已丢失的位置。旧文本可读，普通变量输出不变；旧读端会拒绝含
   `accessors` 的新文本，不能声称双向兼容。

**出口：** `:classes` 通过，§5 的 AST/serde 组全绿；旧构造器、默认 handler 和旧文本都有正向调用。此阶段仍可用手工树独立验证，不要求解析器已生成访问器。

### P2. 打通三条声明路径和引用形式

1. `PropertyParseResult` 追加不可变访问器列表，包括缺 `INDENT` 的提前返回。`PropertyAccessorOutcome` 保留 `endByte`、
   `completeHeader`，增加可空访问器。`parseProperty` 在吃掉 `get/set` 后立即保存关键字 token，传入 `parsePropertyAccessor`
   ；引用目标成功后立即用该目标 token 的 `source()` 与 `tokenRange` 构造 `IdentifierExpression`。不得从后续的 `previous`
   或变量文本搜索名字。
2. 在非拒绝分支按源序追加结果；保留原来的分隔、占位、锁风格、进度守卫、`previousRejectedBlock`、`endedByRejectedSuite` 和
   `finishStatementProvisional`，不为构树二次扫描。三条 `parseVariable` 路径都传入列表。用同一个最终变量实例绑定适用的
   name/type/value/property/trailing 帧，不先绑定再复制变量。
3. 引用范围从关键字起到目标末，不含外层逗号、分号、注释或换行。变量结束取原属性消费末端、类型、初值、已发布项、恢复注解末端的最大值；不能因尾部坏项未发布而缩短。保留
   `variable_statement` 和原 `:=` 范围。

**出口：** A 和 §4 的 V1、V3 中引用部分、R1–R3 中纯引用部分通过；`Sample2.gd` 的 `render_distance` 恰有 SET，目标
`_set_render_distance`。先检查 `parse`、`parseStrict` 和 serde 的同一目标，再接入代码体。

### P3. 保留代码体，同时隔离被拒绝的项

本阶段的语句体、注解和诊断改造必须一起验收。只把 `parseIsolatedSuite` 改成返回 `Block` 不足以交付。

**P3.1 传递已有的 suite。** 在 `parsePropertyAccessor` 读 `set(name)` 时，成功消费名字后、`consumeCloser` 之前保存名字
token，用它构造 `Parameter`。沿用 `PARAMETER_LIST` 结构帧和 GET 可选空括号的检查。用“头完整且允许代码块”决定是否保留；
`parseRejectedInlineAccessorSuite`、未知/重复项及残头一律走仅排空模式。

将 `parseIsolatedSuite` 的内部返回值扩为实际 `Block`、可空布局帧和本次消费末端，复用 `parseSuiteWithLayout` 的
`SuiteResult`，不重新解析。两个排空调用点只取末端。保留 `try/finally` 中 pending annotations、`isolatedFallbackFrame`、
`lambdaEnded` 及新增保留模式的保存/恢复。`PROPERTY_ACCESSORS` 结构帧只为原拒绝项行内排空服务，不能把嵌套调用、数组、字典的逗号当外层分隔符。

代码节点从 `get/set` 开始，结束至少覆盖头部冒号、`Block` 和本次收集的恢复注解；仍仅检查进入前记录的注解列表新增后缀。`Block`
原样使用 suite 范围，不能用下一项或外层 DEDENT 的位置填尾。注释沿用 `doc/godot-java-parser-implementation.md`
§5.4：体内整行/尾注释和 region 进入体，头行尾注释不落树，项间和属性外注释沿用 `commentCursor` 边界，不把外层注释吃进体。

**P3.2 一条注解只发布一次。** `:3376–3382,3464–3491,5559–5578,5592–5597,5780–5796,7515–7523` 显示同一注解可能先作为语句前缀交给
`Block`，结算时又进入 `activePropertyRecoveryAnnotations`。保留现有变量侧恢复列表及其源码顺序，禁止双挂或复制一份注解。

- 保留模式下，让合法语句注解和合法 `@warning_ignore_start` / `@warning_ignore_restore` 像普通 suite
  一样进入体；现有隔离分支会丢掉独立指令，需单独处理。非法独立指令、错误层级、悬空注解继续走原收集路径。`match` 分支层级仍执行其专门规则（
  `:6332–6349,6381–6392`）。
- 只要属性恢复收集器处于活动状态，**保留和排空两种模式都要去重**。每次收集时把同一注解记入属性级身份集合。在每层 suite
  结算完尾部 pending、算出原 `blockEnd` 后、冻结 `statements` 前（`:5356–5365`），仅从本层直接语句中过滤已归变量的注解，嵌套
  `if`、lambda 也执行。保持原有末端，不重建已绑定宿主，不逐层扫描全部历史注解或子树。身份集合和有序列表一起建立、恢复和释放。
- `AstSexprSerdeTest:371–388` 的两条恢复注解继续存在；旧断言“变量所有子节点等于恢复注解”改为精确的
  GET、第一条恢复注解、SET、第二条恢复注解顺序；两体中均不得再包含这两条。带恢复注解的直接兄弟范围可重叠，按起点排序，不能靠范围包含来去重。

**P3.3 明确恢复宿主。** 沿用 `RecoveryTransactionTracker` 的同代可达性和 `DiagnosticCodes`
配对规则。先验证上游构树，再逐个迁移因子树从不可达到可达而失效的旧断言，不能一律接受两种 owner。

| 发生位置                           | 目标及依据                                                                                                                                                                         |
|--------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 重复、混写、未知、头部和列表错误；被排空体的普通槽位错误   | 仍由 `VariableDeclaration / variable.property` 承担；行末独立尾错沿 `statement.trailing`。保留 `isolatedFallbackFrame` 的授权回退，不给丢弃的节点绑定对外链接                                                   |
| 保留体中 `var = 1`、`var y = [1 2]` | 分别指向实际局部变量的 `declaration.name`、`variable.initializer`。与同语句位于普通函数时一致。更新 `GdScriptParserErrorRecoveryTest:5600–5606` 和 `GdScriptParserRangeInvariantTest:1099–1104`，另在被拒绝体复测原回退 |
| 保留体中的 `match` 分支非法层级/悬空注解      | `MatchStatement` 现在可达，原已绑定的 `match.section` 生效，注解仍在变量恢复列表。对照 `GdScriptParserErrorRecoveryTest:7177–7202,7396–7427,7519–7544`：200 个重复输入的第一项归存活 match，其余 199 项归变量，不能只改成“非空”     |
| 普通悬空/非法层级注解、注解实参内部的坏表达式        | 保留 `settlePendingAnnotation` 的变量回退、注解自身的 `annotation.arguments`，用 `GdScriptParserErrorRecoveryTest:7017–7047` 校验。体内表达式错误优先归其实际存活槽位                                            |
| 头行词法错误                         | 访问器自身的头（如 `get: §`）和仅排空路径保持 `variable.property`；保留体内嵌套 suite 的头按普通函数体处理，如 `elif ok: §` 归存活的 `ElifClause / suite.body`。见 R5a                                                   |
| 保留体自身的缺缩进、布局和语句熔断              | 将 `PropertyBlockAccessor` 加入 `DiagnosticCodes` 的 `suite.body` 合法宿主，只有代码访问器可作此宿主。构造后绑定 `SuiteResult.layoutFrame()`；内层 `if` 等仍绑定到自己的 suite 宿主。拒绝体不创建可发布宿主                       |

**先区分头的层级，再创建体的帧。** `parseSuiteImpl:4702–4714` 在进入语句循环前就认领同逻辑行词法错误。
`isolatedFallbackFrame` 贯穿整个访问器，不能仅靠它判断当前是不是访问器自身头。由 `parseIsolatedSuite` 仅向直接调用的 suite
传入“访问器自身头”标记，嵌套调用不继承；保留体中的嵌套头走 `newSuiteLayoutFrame` 和原有
`claimSameLogicalLineHeaderLexicalErrors`，由相应构造完成绑定（如 `:5878–5886`）。无存活宿主时仍沿授权链回退，不扩大跨行认领范围。

`parseSuiteImpl:4749–4763,4794–4813` 在隔离模式下会清空 `suiteBodyFallbackFrame`。实测 `var p:\n\tget:\n` 后接 105 行
`\t\t, +\n` 和 `var after = 1\n`，当前 `parse.statement.too_many_errors` 链接为空，普通函数对照有 `suite.body`
。在保留模式下启用已有普通 suite 的布局帧创建、嵌套保存和恢复（含 lambda 分支），保留 `variable.property` 回退。不要仅放宽允许为空的
code 或给所有变量开放 `suite.body`。被拒绝且确无存活 suite 宿主的熔断沿用现有独立诊断规则。

**出口：** B、V2–V4、R1–R6（含 R4a、R5a）、§5 的解析/恢复组和 AST/serde 组全部通过。对照被拒绝与被接纳的相同坏体，断言诊断码、数量和范围，并用
`assertSame` 指向最终 AST 中唯一正确的 owner。

### P4. 检查消费端，最后更新事实文档

1. `CompletionContextAnalyzer.pathAt` 将首次下钻到这些新子树；按 `doc/pure-java-recovery-and-completion-plan.md` §4.4 和
   §4 的 C1 复核已有补全。只处理新增树边引入的回归，不新增属性专属 `Kind`。当前 `set(|): pass` 实测为 `CALL_ARGUMENT`，是既有
   token 分类限制，不把它作为此次 AST 接线的修复门槛。
2. `explorer-web/src/main/java/dev/superice/gdparser/explorer/ExplorerTree.java:58–64,130–173` 已走 `getChildren()`
   ，默认把陌生节点标为 `Node`。按 Web 计划 §2，核心交付先验证可遍历、无崩溃、原有投影和浏览器门禁不退化。**改 `explorer-web/`
   须另获授权**；获准后在独立批次加两个显式标签及 GET/SET，沿用 `Block`，在 `ExplorerProjectionTest`、`GateCases`、
   `GateJvmTest` 增加 A、B 和一个损坏输入，验证缩进、原成员标签、节点预算和浏览器对等。不改 `known-differences.json` 掩盖新增差异。
3. 实现和验证完成后，再修改 `doc/godot-java-parser-implementation.md` §3、§5.2、§9 以及 `doc/architecture-overview.md` 的
   AST/兼容说明。同步删除 `GdScriptParserTest:613–623` 和 `parseIsolatedSuite` 中“没有节点、丢弃全部语句”的过时描述。代码用
   `///`，record 组件说明用类型上的 `@param`；仅解释不直观的约束，例如占位与锁风格为何分离、恢复注解为什么只能挂一次，不写计划编号、开发过程或逐行复述。

**出口：** C1 和 §5 消费端检查完成，明确记录浏览器是否实跑、Web 授权范围及未验证项。未获授权时不修改 Web
文件、构建脚本或配置，不把专用标签列为已交付。事实文档以最终代码和测试为准。

## 4. 验收矩阵

以下 `\n`、`\t` 是实际换行和 tab 的简写，`<caret>` 表示移除后计算 UTF-8
光标偏移。合法用例同时走容错和严格入口，要求零错误、对应结构相同；非法用例要求容错解析终止、严格入口抛错，使用既有注册
code，不只断言消息。除专测 EOF 外，在坏属性后接健康声明并核对名字、类型和层级。

| 编号       | 输入或既有样本                                                                                                                                                                                                                                                                                                  | 可判定的通过条件                                                                                                                                                                                                          |
|----------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| V1 引用    | A、`var p: set = s`、`var p := 0: set = s, get = g`、`var p:\n\tget = g,\n\tset = s`；另测同行 `,` 后显式反斜杠续行、`; var t = 1`                                                                                                                                                                                        | 方向、目标名、顺序、每个切片准确；赋值和类型标记原样保留，分号后 `t` 独立；同名文本多次出现时取对应 token                                                                                                                                                        |
| V2 代码    | B；GET、SET 分别单独出现；`get: return 1; pass`；多行 `if/else`、局部 `var`、嵌套 `match`、`var cb = func(): return v`                                                                                                                                                                                                      | `Parameter` 只覆盖名称，赋值为 `ExpressionStatement → AssignmentExpression`；逐层断言返回值、分支、局部变量和 lambda 的实际节点，不能出现合成成员或空壳。GET 两种拼写结构一致                                                                                         |
| V3 作用域   | `class A:\n\tstatic var 数量 := 0:\n\t\tset(值): 数量 = 值\n\t\tget(): return 数量\n\tvar ok = 1`；`@export`、普通 `var`、`const`、`var get = 2`、函数中 `var set = 1`                                                                                                                                                     | 访问器只出现在对应成员；静态标记、外层注解、兄弟层级、普通标识符不变。另测局部 `var x:` 后换行仍报缺类型，常量不能产生访问器                                                                                                                                               |
| V4 真实语料  | `Sample9_Properties.gd` 原文件和 CRLF 转换；`Sample2.gd`                                                                                                                                                                                                                                                        | Sample9 逐声明核对 **16 个属性、22 个访问器，20 个代码体、2 个引用**。`health` 引用 `_get_health`、`_set_health`；`exported_health` 先 SET 后 GET；`validated_name` 的 SET 含 if/else，`instance_count` 静态，`level` 有局部变量。样本中普通变量/常量为空。Sample2 见 P2 |
| R1 重复/混写 | `GdScriptParserRecoveryBoundaryTest.mixedStyleAccessorsHaveOnePrimaryDiagnostic` 六组；`get = g1, get = g2, set = s1, set = s2`                                                                                                                                                                             | 每个被拒项在其 `get` / `set` 三字节上仅一个 `parse.property.duplicate_getter`、`duplicate_setter` 或 `invalid_accessor` 主诊断；只留首个接纳项，后例保留 `g1,s1`；`var/func/enum` 后继存活                                                             |
| R2 头部与列表 | §2.2 两个残头对照；`set:`、缺 `)`、`get =`、非法同行代码、未知首项、`get = g\n\tset = s`（缩进属性内）、尾逗号及双逗号                                                                                                                                                                                                                         | 坏头不造假节点；残头和未知项不锁风格；缺逗号保留两项并报一次 `parse.missing_separator.comma`。同行逗号后硬换行不得吞下一成员；`get:` 后直接同级 SET 应保留 GET 空体和 SET                                                                                                   |
| R3 排空    | `get = g,` 后接重复代码 GET，体为 `var local = [1 2]`，再接 `set = s`；`rejectedInlineAccessorYieldsOnlyOuterPropertyCommas`、`lambdaInsideRejectedAccessorDoesNotEndTheNextFunctionInitializer`                                                                                                                       | 前例依次为重复 GET、缺逗号，均归变量；只留两个引用，`local` 不可达。后两例内层逗号不分项，合法 SET 及后继函数的二元表达式完整                                                                                                                                           |
| R4 注解/注释 | `annotationsStayIsolatedInPropertySuitesAcrossStandaloneDirectives`、`scopeAwareAnnotationsValidateLevelsTargetsDanglingAndPropertyRecovery`、`manyDuplicatePropertyGettersWithRecoveryAnnotationsPreserveOrderEnvelopeAndOwnership`、`propertyRecoveryConsumesInternalCommentsWithoutLeakingIntoClassBody` | 按 P3.2–3.3 逐项核对数量、顺序、身份和归属；再测嵌套块里非法 `@export`、合法前缀跨独立指令、体内 `#region`/`#endregion`、头尾和项间注释。遍历及完整 serde 往返后，每条恢复注解只见一次，无泄漏                                                                                          |
| R5 存活体损伤 | `var = 1`、`var y = [1 2]`、`return a.`、`get: §` 后有正常体；第一个方向损伤，第二个方向健康                                                                                                                                                                                                                                     | 对照 P3.3；缺名后缀保留 `MissingAttributeStep`，健康方向及后继成员可达。对每条 ERROR 查 code、范围、`RecoveryLink` 身份、facet 和允许配对，不能把损伤改成成功或全挂变量                                                                                                |
| R6 布局/压力 | P3.3 的 105 行输入，分别置于保留 GET、内层 `if`、重复 GET；再测缺体、EOF、无末尾换行和连续复用同一 `GdScriptParser` 先坏后好                                                                                                                                                                                                                     | 以既有 `@Timeout` 和布局检查保护终止；每个触发的 suite 仅一个熔断诊断，前两例分别归访问器、`if` 的 `suite.body`，第三例不链接废弃体。`after` 存活，后续解析无残余帧、注解或 lambda 状态                                                                                            |
| C1 补全    | `var p:\n\tget: return self.na<caret>`、`var p:\n\tset(v): self.<caret> = v`、`var p: get = rea<caret>`、`var p:\n\tget:\n\t\treturn f(<caret>)`                                                                                                                                                            | 前两例 `MEMBER_ACCESS`，接收者分别为 `[20,24)`、`[16,20)`，替换区 `[25,27)`、`[21,21)`；引用为 `IDENTIFIER`、`[13,16)`；空实参为 `CALL_ARGUMENT`，后两例无接收者                                                                                    |

对 A、B、V3、R1、R4、R5 增加 LF/CRLF、中文和多字节注释前缀对照。用原始 UTF-8 字节切片独立检查名称、参数、头、体和尾界，`Point`
的行列从零开始且列按字节计。沿 `getChildren()` 递归检查父包子；诊断须在源内，不要求落在 owner 范围内。复用
`GdScriptParserRangeInvariantTest.assertDiagnosticInvariants`，再对关键位置显式 `assertSame`，防止“允许为空”掩盖宿主丢失。测试用
JUnit 5 的 `assertInstanceOf`、`assertThrows`，不依赖字符串化整棵树来判定节点类型。

### R4a. 被排空的体仍可通过注解实参留下子树

```gdscript
var p:
	get: pass
	get:
		@export(func(): @export pass)
var after = 1
```

这是非法输入恢复用例。实测变量上有两条恢复注解，但外层注解实参保留了 lambda，内层 `@export` 又在 lambda 的 `Block`
中。按直接子节点遍历，字节 `[42,49)` 的同一对象出现两次，紧凑序列化写出三处 `annotation-statement`。去掉内层 `@export`
后只有一处。

验收：仅发布首个 GET，`after` 独立。重复 GET 诊断一次、层级错误两次。变量按源序保留 `[26,55)` 和 `[42,49)` 两条注解，外层实参仍是
lambda，体内只留 `pass`。用不跳过重复身份的遍历分别检查原树、compact 和完整 pretty 往返树，每个注解范围恰出现一次。再去掉首个
`get: pass`，验证保留模式下同样唯一，按变化后的源码重算范围。

### R5a. 访问器自身头与嵌套头的词法认领

```gdscript
var p:
	get:
		if ready:
			pass
		elif ok: §
			pass
var after = 1
```

用 LF 和 CRLF 分别解析。当前 `parse.lexical.error` 指向 `variable.property`，同一 `if/elif` 放入普通函数时已指向
`ElifClause / suite.body`（`GdScriptParserErrorRecoveryTest:10446–10453`）。实施后要求保留体与普通函数一致：仅一条词法错，覆盖
`§`（LF `[44,46)`、CRLF `[48,50)`），`assertSame` 指向返回树中的首个 `ElifClause`，`after` 存活。

对照：把 `§` 移到 `get:` 后，仍归 `p / variable.property`（`:10509–10516`）；在原例首个 GET 前插入 `get: pass` 使坏体被排空，保留重复
GET 诊断且词法错仍归 `p / variable.property`；只删去 `§` 则零诊断。

## 5. 可执行检查与交付条件

在当前检出根目录、JDK 25、Linux 下逐组运行。基线只执行过 `:classes` 和以下第一条定向测试命令：9 个测试类中选中 118
项，失败、错误、跳过均为 0。它验证旧行为，不是新功能通过证明。

```bash
script/run-gradle-targeted-tests.sh --gradle-task :test --tests 'GdScriptParserTest.property*,GdScriptParserCorpusTest.property*,GdScriptParserRecoveryBoundaryTest,GdScriptParserErrorRecoveryTest.*roperty*,GdScriptParserRangeInvariantTest,DiagnosticRecoveryFoundationTest,NodeChildrenTest,ASTWalkerTest,AstSexprSerdeTest'
```

实施阶段按涉及范围使用以下组，先局部验证，再对最终改动执行相关组。新增用例放入所列类；若另建测试类，必须加入命令并核对 XML
实际命中。

```bash
./gradlew :classes --no-daemon --info --console=plain
script/run-gradle-targeted-tests.sh --gradle-task :test --tests NodeChildrenTest,ASTWalkerTest,AstCollectionFreezeTest,AstSexprSerdeTest
script/run-gradle-targeted-tests.sh --gradle-task :test --tests GdScriptParserTest,GdScriptPropertyAccessorTest,GdScriptParserCorpusTest,GdScriptAstContractTest,GdScriptParserFacadeTest,GdScriptParserLineContinuationTest
script/run-gradle-targeted-tests.sh --gradle-task :test --tests GdScriptParserErrorRecoveryTest,GdScriptParserRecoveryBoundaryTest,GdScriptParserRangeInvariantTest,DiagnosticRecoveryFoundationTest
script/run-gradle-targeted-tests.sh --gradle-task :test --tests GdCompletionContextTest
script/run-gradle-targeted-tests.sh --gradle-task :explorer-web:test --tests GateJvmTest,ExplorerProjectionTest
script/run-gradle-targeted-tests.sh --gradle-task :explorer-web:browserTest --tests ParityBrowserTest,ExplorerPageBrowserTest
```

浏览器组依赖 Chromium，按 `explorer-web/src/test/web/README.md` 使用已配置环境；受阻时单列原因，JVM 通过不能代表浏览器通过。现有
Web 样例不自动证明新语法：未改 Web 时至少在现有页面输入 A、B，检查子树与诊断；若获准加标签，再验证两端专门样例。

各阶段只改授权范围，每批最多五个文件。按仓库规则并行调研和分组验证，写入同一 Gradle
输出的命令串行执行。实施结束以结构、范围、恢复、兼容和消费端证据独立复核，不凭“编译成功”或“旧测试全绿”放行。对新增边界要求附最小输入、触发路径和对照结果；专用于非法输入的恢复规则用负例验证。若必须改变全局恢复算法、重构
AST 层次或升级序列化协议，先隔离该问题，列出输入、因果链、影响及可选代价，待确认后再处理，其他独立阶段照常推进。

## 6. 实施记录

本轮获准修改 `explorer-web/` 的标签和相应测试。构建配置只按授权将 JetBrains annotations 版本改为 `24.0.1`。每阶段的测试数为本阶段定向结果，重复运行不累加。

### P0 基线

- [x] P0.1 在 `50d49c2` 重放 A、B 和两个样本。严格解析成功，A/B 的子节点与 §1 一致；Sample2 的 `render_distance` 无子节点，Sample9 的 `health`、`validated_name` 都只有类型和初值。原断言保留，结构反例在 P2/P3 接线前分别运行。
- [x] P0.2 `AstSexprSerdeTest.legacyVariableDocumentsRemainCanonical` 固定旧写端输出的 `var x` 与 `var p:\n\tget:\n\t\t@export` 两份 compact 文本，不依赖新解析器生成预期。首次 `:compileJava` 因 15.0 只提供自动模块 `annotations` 失败；按授权改为提供 `org.jetbrains.annotations` 的 24.0.1 后，§5 基线 9 类 119 项通过，含新用例。
- [x] P0.3 旧解析器错误对照如下，统一 LF、每级一 tab、尾接 `var after = 1\n`，实测 `after` 均在顶层。除注明者外 owner 是 `p / variable.property`。下列 `a:b` 是 UTF-8 半开范围，code 省略 `parse.`，顺序即报告顺序。各缩进项用 `var p:\n\t` 开头。
  - R1 同行 `var p: get = g1, get = g2, set = s1, set = s2`：`property.duplicate_getter@17:20, property.duplicate_setter@37:40`。六组混写按 `mixedStyleAccessorsHaveOnePrimaryDiagnostic` 的顺序、去除前缀后：单条 `property.duplicate_getter`（18:21、21:24）、`property.duplicate_setter`（18:21、24:27）、`property.invalid_accessor`（18:21、21:24）。
  - R2 `get =` 后接 `set(v): pass`：`property.invalid_accessor@12:13`；中间插入 `get = foo,` 并把末项换成 `set = s` 则另有 `property.duplicate_getter@15:18`。`set: pass`：`property.invalid_accessor@8:11, declaration.missing_name@8:11`。`set(v\n\tget = g,\n\tset = s`：`missing_closer.parameter_list@13:13, property.invalid_accessor@12:13, syntax.unexpected_token@13:14, property.duplicate_setter@25:28`。
  - R2 `oops = q, get = g`、`get = g,`、`get = g,, set = s`、同行 `var p: get: return 1` 分别只有 `property.invalid_accessor`（8:12、15:16、16:17、5:6）；`get = g\n\tset = s` 只有 `missing_separator.comma@16:16`；`get:\n\tset(v): pass` 只有 `syntax.unexpected_token@12:13`。
  - R3 `discardedAccessorStillReportsIndependentSuiteDamageAndDoesNotTaintNextAccessor`：`property.duplicate_getter@18:21, missing_separator.comma@39:39`。
  - R4 `annotationsStayIsolatedInPropertySuitesAcrossStandaloneDirectives` 的坏输入：`syntax.unexpected_token@96:130, annotation.dangling@15:49`。混合 `@warning_ignore(1+)` / `@export`：`missing_expression.binary_right@32:33`（前一注解自身的 `annotation.arguments`）、`annotation.dangling@15:34, annotation.invalid_level@46:53`。R4a：`property.duplicate_getter@19:22, annotation.invalid_level@42:49, annotation.invalid_level@26:55`。
  - R5 GET 内 `var = 1`、`var y = [1 2]`：`declaration.missing_name@15:18, missing_separator.comma@35:35`；普通函数 `func f():` 对照为 11:14、30:30，归两个局部声明的 `declaration.name` 和 `variable.initializer`。前置另一 `get:\n\t\tpass` 时先有 `property.duplicate_getter@21:24`，随后两错 28:31、48:48 仍归变量。`return a.`：`attribute.missing_name@23:24`。自身头和 R5a 各一条 `lexical.error`，分别在 13:15、44:46。
  - R6 保留 GET、其内 `if true:`、前置 `get: pass` 的重复 GET 三组，第三组先报 `property.duplicate_getter@19:22`。各报 102 条 `syntax.unexpected_token`（首字节依次 15、27、26，步长 6、7、6，每条长 1），末条 `statement.too_many_errors`（624:625、737:738、635:636）无链接。

**P0 双审修订（A、D）**：初版漏录同行硬换行、行内排空和重复注解，R4 的偏移也缺少完整上下文。逐项用未接线的解析器复测如下，默认仍接 `var after = 1\n`，后继存活；除显式例外均归 `p / variable.property`。

- V3 `func f():\n\tvar x:\n` 报 `missing_type.variable@16:17`，归局部 `x / variable.type`。`var p: get = foo()\n` 报 `statement.trailing@16:18`，归 `p / statement.trailing`。
- R2 `var p: get = g,\n` 报 `syntax.unexpected_token@14:15`，不同于缩进尾逗号；`var p:\n\tget:\n` 只报 `syntax.unexpected_token@12:13`。
- R3 `rejectedInlineAccessorYieldsOnlyOuterPropertyCommas`：在 `var p:\n\tget = g,\n\t` 或 `var p: int: get = g, ` 后拼 `set(v): return f(1, 2), set = s\n`，分别只有 `property.invalid_accessor@18:21` 或 `@21:24`。体换为 `pass`、`return [1, 2]`、`return {1: 2, 3: 4}` 亦同。按原测试顺序（pass、调用、数组、字典）再追加 `, set = other`，第二条均为 `property.duplicate_setter`，缩进组 41:44、51:54、50:53、56:59，同行组 44:47、54:57、53:56、59:62。
- R3 `lambdaInsideRejectedAccessorDoesNotEndTheNextFunctionInitializer` 的 `+` 和 `*` 两例只有 `property.invalid_accessor@18:21`，后继是函数 `after`。同行前缀接 `set(v): return (1` 时主错后另有 `missing_closer.grouping@38:38`，换为 `set(v):\n\tvar leaked = 1` 则仅主错。
- R4 混合注解的原文是 `var p:\n\tget:\n\t\t@warning_ignore(1+)\n\tset(v):\n\t\t@export\n\t\tvar local = 1\n`。嵌套 `var p:\n\tget:\n\t\tif true:\n\t\t\t@export\n\t\t\tpass\n` 为 `annotation.invalid_level@27:34`。`class A:\n\tvar z:\n\t\tget = g # c\n\t\t\tpass\n` 为 `property.invalid_accessor@31:34`，归 `z / variable.property`。
- R4 `var prop:\n` 后重复 200 次 `\tget:\n\t\tmatch x:\n\t\t\t@export\n`。399 条均归 `prop / variable.property`；第 0 至 199 组，除首组外先报 `property.duplicate_getter`（39:42 起，步长 28），每组均报 `annotation.invalid_level`（30:37 起，步长 28，末条 5602:5609）。
- R4a 去掉首个 GET 只余两条 `annotation.invalid_level`（31:38、15:44）；R5a 前置 `get: pass` 则依次为 `property.duplicate_getter@19:22, lexical.error@55:57`。

P0 复审：`review-expert-a`、`review-expert-d` 均已确认修订并通过。

### P1 节点与持久化

- [x] P1.1 新增两类访问器、变量列表和两个默认回调，保留七参/八参构造；`:classes` 已通过。
- [x] P1.2 全节点反射样本、交错源序、剪枝与默认分派、形参约束和列表冻结均已验证。
- [x] P1.3 两类访问器注册，读写端共享变量可缺省列表规则，旧文本可读、普通变量保持原输出。
- [x] P1.4 手工树覆盖 SET 在前、单引用、完整往返、去范围模式和错误字段。`:classes` 与 §5 AST/serde 4 类 46 项通过，无跳过。

P1 双审修订：A 提出的显式 `nil` 已复现，`(target (identifier-expression (name nil)))` 和 SET 参数 `(name "v") (range nil)` 曾生成无名或无范围的子节点。仅在新访问器构造时限制必需字段，不改变旧节点解码。A、D 均指出仅换标签会混入未知字段错误；现用本身合法的 `(accessors (list (pass-statement)))` 单独验证错类型，实测被拒于 `accessors[0]`。

P1 复审：A、D 均通过。

### P2 引用

- [x] P2.1 保存关键字、引用目标及其字节范围。接线前 A 的访问器数量断言实测为 0 而非 2，接线后通过。
- [x] P2.2 三个入口和缺 INDENT 提前返回均已接入；非拒绝项按序发布，方向占位与风格锁定仍独立。覆盖残头、重复、混写和后继成员。
- [x] P2.3 LF/CRLF、重复中文目标、显式续行、分号、推断类型和 Sample2 验证通过；P1 修订后 AST/serde 47 项、P2 解析与恢复 121 项，合计 168 项均通过。

P2 审阅：A 指出 `var p: get = g` 已在分派时确认等号；核对唯一调用点中间无消费后，直接推进该 token，保留缺方法名的恢复。

P2 补测（D）：`var p: get = g1, get = g2, set = s1, set = s2` 两个错误应精确定位 17:20、37:40，在 `# 中文\r\n` 后为 27:30、47:50。嵌套类中 `@export var p: int: get = g`、`var get = 2`、`const C = 1` 及函数内 `var set = 1` 并存时，只有 `p` 有 GET；实测并分别加了范围和层级断言。

P2 复审：7 类定向 62 项通过，A、D 均已确认。

### P3 代码体与恢复

- [x] P3.1 B 接线前实测 0 个访问器，接入套件后通过，三条入口共用读头与体构造。局部变量、分支和参数不提升到类体。
- [x] P3.2 属性内按身份收集恢复注解，保留与排空路径都在冻结各层语句前去重。R4a 原树和两种完整格式往返均只见两条注解；合法独立指令、注释和 region 保留在对应体中。
- [x] P3.3 保留体恢复局部声明、match 和嵌套 suite 的宿主，代码访问器绑定自身布局帧；自身头错误与排空回退仍归变量。200 个 GET 中首个 match 存活，后 199 个回退。R6 三组熔断分别归 GET、内层 if 或保持无链接。§5 前三组共 14 类 763 项通过，未跳过。

**P3 双审修订**：以下均先经 `GdScriptParserFacade` 复现，错误输入用于检验容错。除 EOF 专例，体后均检查健康后继。

- A、D：`var p:\n\tget:\n\t\t)\n\t\tpass` 中独立 `)` 原归变量，移入 `if true:` 仍然如此。现取最近的存活 `suite.body`，分别归 GET 和 if；同行 `pass )` 仍归 `pass / statement.trailing`，重复 GET 回退变量。
- D：同一 GET 体中 `$foo//` 丢弃表达式后原绕过 GET；`var cb = func(x, x = func(): return =3): pass` 的内层返回值错误也越过签名。现保留原有套件授权链，分别归 GET 和外层 lambda 签名。未附着的注解仍单独回退变量。
- A：`var p:\n\tget: pass\n\tget:\n\t\t@export(func():\n` 后接 102 行 `\t\t\tvar\n`、`\t\t\tpass)`。重复 GET 不发布，但恢复注解保留了 lambda，原熔断无链接。现在两种体均建立临时帧，交由已有可达性检查结算，熔断归 `LambdaExpression / suite.body`。无存活体的 R6 仍无链接。
- A：GET 中 `@warning_ignore_start("unused_variable"` 缺 `)` 或错写 `]`，原以正常指令入体并干扰后续合法 start。属性内检查参数闭合结果；坏指令只进恢复列表，闭合错误归自身 `annotation.arguments`，正常指令仍入体。
- D：GET 末行 `@warning_ignore_restore("missing") # tail`、`@export # tail`、`@warning_ignore("x") # tail` 的注释原漏到类体。现指令或前缀归变量，`# tail` 单独留在原块，下一行外层注释仍归外层。
- D：补齐 R5 同一坏体的保留/排空对照（含中文 CRLF）、`return a.` 诊断范围、R6 三组各 102 个前置错误及熔断位置。EOF 补测最初误将 CR 计入换行诊断；对照 `GdTokenizerTest.crlfNewlinesAreNormalized`、同长 `func test():` 和 token 流确认 `NEWLINE` 只含 LF，空块仍锚定冒号末端。

P3 首次复审：D 确认四项均已解决。A 确认原三项已解决，另发现完整闭合的坏指令也会污染后续状态。实测 GET 内 `@warning_ignore_start("unused_variable" §)` 或 `@warning_ignore_start("unused_variable", 1)` 后接同名合法 start，原错误之外还误报重复。现检查本条指令的语法、换行和全部参数，属性内仅在整条有效时提交本条涉及的警告名。start、restore、重复键、合法多参数均已对照，原例只剩首条自身的错误。根库 16 类 1,856 项通过（含补全和 CRLF 锚点）。

P3 复审结论：A 对警告状态修订独立复测 15 组输入后通过。A、D 均已确认各自提出的问题解决，未调整全局恢复算法。

### P4 消费端与文档

- [x] P4.1 C1 的两处 `self` 接收者、替换范围和引用标识符均与矩阵一致，空实参为 `CALL_ARGUMENT`，替换区 `[24,24)`。另测未闭合调用和 CRLF 中文成员。`GdCompletionContextTest` 1,084 项全过，无需修改分析器；缺参数的 `set(|)` 仍是原有 token 分类限制。
- [x] P4.2 JVM：A、B 和 `get: return a.` 后接正常 SET、`after` 加入共用样例。接线前两项投影断言实测出现通用 `Node`；增加两类访问器的 `kind=GET/SET` 标签后，参数、`Block`、错误标记、后继成员和节点截断均通过。`GateJvmTest`、`ExplorerProjectionTest` 共 47 项通过。
- [x] P4.2 浏览器：使用本机 Chromium 147 实跑 `ParityBrowserTest` 和 `ExplorerPageBrowserTest`，16 项全过。27 个门禁样例中 23 个完全一致，含新增的三个属性样例；4 个既有 Unicode 差异按原清单验证，未增加例外。另在实际页面输入 A、B 和坏 getter，确认方向、字节范围、错误标记与健康兄弟，控制台无异常。
- [x] P4.3 已按实际产物更新 `godot-java-parser-implementation.md` §3、§5.2、§9 和 `architecture-overview.md`，说明作用域、访问器结构、恢复归属、旧构造器和新旧读写端的兼容方向。移除旧的“只消费”说明。

P4 文档审阅（A）：实测 `var p: get = foo()` 保留 `foo`，`()` 报 `parse.statement.trailing`，链接为 `p / statement.trailing`，已补充与列表错误的区别。手工合并访问器列表时，传入三项 GET，构造和完整序列化往返均保留三项；两份文档现明确 0–2 项及源序是解析器产物的保证，不是构造器的语法约束。

P4 补测（D）：`get: return a.` 的点号诊断 `[21,22)` 与缺名标记 `[22,22)` 经 facade 及页面验证，投影测试现分别断言。另实测 GET 中 `@warning_ignore(1+)` 的实参错误归注解、悬空错误归变量，已在 §9 明确区别。

P4 复审结论：A、D 均已确认文档修订及范围断言；Web JVM 复测 47 项通过。

### 最终验收

最后一轮代码修订后，根库定向 1,856 项（§5 四组及 `GdTokenizerTest.crlfNewlinesAreNormalized`）、Web JVM 47 项、Chromium 16 项，共 **1,919 项通过，无失败、错误或跳过**。浏览器复测仍为 23 个完全匹配、4 个原有差异。未实施全局恢复、AST 层次或协议重构，无待确认的架构问题。

环境说明：IntelliJ 检查仍报告 `gdparser` 未读取 `org.jetbrains.annotations`，部分文件检查超时。已核实 `module-info.java` 和编译后的 `module-info.class` 都有该 `requires`，Gradle 使用授权的 `24.0.1` 编译和定向测试通过；未改 IDE 配置。
