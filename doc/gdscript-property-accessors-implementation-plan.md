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

## 7. 后续计划：可扩展的语法锚点与属性访问器补全（方案 C）

**状态：P5–P9 已实施并通过双人复审，基线 GDParser 0.8.1。** §1–§6 是已完成的 AST 工作及其历史记录。P4.1 中
`set(<caret>)` 的既有限制从 P5 起成为修复目标，不回改原验收结果。下文行号指 0.8.1，输入记法沿用 §4。
本轮交付的是**补全上下文**，不生成候选，不增加公开 `Kind`，不改变语法、AST 发布条件、诊断或序列化。

### P5. 先固定行为与边界

用 `GdScriptParserFacade.parseCompletionContext` 复现，再用同一源码的 `parse` 检查访问器与诊断。
0.8.1 实测（非修复后结果），下表各行均以 `var p:\n\t` 开头：

| 后续源码                        | UTF-8 光标 | 0.8.1           | 目标               | 说明                     |
|-----------------------------|----------|-----------------|------------------|------------------------|
| `set(<caret>`               | 12       | `CALL_ARGUMENT` | `PARAMETER_NAME` | 未闭合，尚无 SET 节点          |
| `set( <caret> ): pass`      | 13       | `CALL_ARGUMENT` | `PARAMETER_NAME` | 缺名称，不发布 SET            |
| `get(<caret>): pass`        | 12       | `CALL_ARGUMENT` | `UNKNOWN`        | GET 的括号不接受参数           |
| `set(v): <caret>`           | 16       | `UNKNOWN`       | `SUITE_START`    | SET 为 `[8,15)`，光标已在节点外 |
| `set(v): <caret>\n\t\tpass` | 16       | `UNKNOWN`       | `SUITE_START`    | 完整输入，零诊断               |
| `set(\n\tget: <caret>`      | 19       | `CALL_ARGUMENT` | `SUITE_START`    | GET 已保留，上一行的调用误判仍在生效   |

**根因与分工。** `GdScriptParser.java:8010–8051,8207–8284` 在参数齐备前已知道访问器身份；残头不一定发布节点。
`CompletionTokenStream.java:310–341,386–414` 仅将函数和 signal 参数表认作签名，把 `set` / `get` 后的 `(` 当调用，
只在函数帧的 `RETURN_TYPE` 后开体入口。`CompletionContextAnalyzer.java:37–80` 查不到空槽时会回退到最内层调用或
`UNKNOWN`。因此由解析器记录已确认的语法事实，补全流确定括号角色和空槽边界，分析器保持原优先级。
不从 `pathAt`、空 `Block`、诊断文本或行首正则反推声明，不伪造 `Parameter`，不延长节点范围。
语法依据见 §1 的 Godot 对照、§2.2 与 `ast/PropertyBlockAccessor.java:19–27`；空槽规则见
`doc/pure-java-recovery-and-completion-plan.md` §4.4。下列访问器分类是本次有意扩展，不是 Godot 候选行为的移植。

**出口：** 在同包新建 `GdAccessorCompletionTest`，用 §8 的固定预期分别验证参数和体入口；
先保存失败输入、实际分类及范围，再在 P8 按组转绿，不把误判写成期望或禁用测试。已有普通函数、真实调用、C1 对照应一直通过。

### P6. 建立可复用的包内锚点通道

1. 在 `gdscript/` 内定义小型 `SyntaxAnchor` 接口和只读 `SyntaxAnchors` 集合（名称为建议）。
   公共部分仅要求**实际 token 的 UTF-8 起始字节与预期 token 类型**。具体事实用各自的不可变 record 表达；
   访问器方向、参数表终点等不升格为所有锚点的可空字段。无 `CompletionContext.Kind`、AST 身份、诊断链接、可变帧或源码副本。
2. `GdScriptParser` 将现有解析主体收敛为共用的内部路径。包内按需入口在一次容错解析中同时取得原
   `AstMappingResult` 与冻结的锚点；普通 `parse`、`parseStrict` 不启用收集，不构造逐条锚点。
   `GdScriptParserFacade.parseCompletionContext` 把同次源码、AST、锚点和原偏移传给分析器，仍只执行一次主解析和现有的补全扫描。
   既有无锚点构造器和分析入口委托空集合，不新增公开重载，不在 facade、全局或线程局部保存结果。
3. 收集器只属于本次调用。按真实 token 源序追加，需等闭合才能定界时在 opener 处预留位置，封口后才冻结，
   不暴露未决对象。解析器已有收尾检查完成后再交付；异常退出丢弃本次数据，借用的实例字段在 `finally` 清理。
   `GdScriptParser.java:297–427` 的顺序复用、结构栈平衡及 `finalizeDiagnostics` 语义不变。
4. `CompletionTokenStream` 为每次扫描创建独立的单向读取位置。按字节分组，允许不同种类的事实落在同一 token；
   仅消费字节与类型都匹配的事实，不按两个扫描器的序号对齐。跳过不认识的种类、过期位置和不匹配项，不把它们挪给下一个 token。
   同位置同类不应重复，测试约束生产者唯一性；冲突时放弃冲突项，不覆盖其他种类。布局、错误和合成 EOF 不是锚点目标。
5. **扩展验收：** 用测试专用的非访问器 record 与访问器事实同位置、不同位置混排，验证冻结后独立读取、同位共存、
   未识别事实不改变分类、错位不串用。以后新增一种事实只需定义载荷、在对应语法分支采集并由需要的消费者解释，
   不改通道、门面签名或 AST。首批不迁移 `func`、signal、类型、字典等现有逻辑，不引入插件注册表或通用事件总线。

**出口：** 新建 `GdSyntaxAnchorTest` 检查空集合、同位多种事实、输入隔离、同一 parser 先坏后好及共享 facade 并发调用。
新旧入口对同一源码的 AST、诊断码/顺序/范围一致；恢复链接按各自 AST 内的 owner 身份及 facet 验证，不跨代比较引用。
尚未接入访问器消费者，P5 的新目标此时不要求通过。

### P7. 首批生产者：访问器声明头

只观察现有消费路径，不增加前瞻、`advance`、同步、诊断或新恢复帧。按下列两类事实实现，所有位置都来自真实 token：

| 事实                   | 采集时机与载荷                                                      | 不能依赖                                 |
|----------------------|--------------------------------------------------------------|--------------------------------------|
| `AccessorParameters` | 真实 `(`、关键字起点、GET/SET、正常分派或被拒、结束字节及结束原因（匹配、错闭合、恢复退出、硬换行、EOF）  | 参数名、右括号或 AST 必须存在                    |
| `AccessorBodyColon`  | 已接纳且 `retain = indented && completeHeader` 的真实 `:`，附关键字起点与方向 | `body` 是否为空、是否有诊断、是否存在 `layoutFrame` |

1. `parseProperty(true)` 确认属性缩进并分派块式头后，在 `parsePropertyAccessor` 成功消费 `(` 时即记录起点，
   在 `consume(IDENTIFIER)` **之前**保住 SET 身份。`get()` 同样记录，`get:` 不造括号。即使缺名、缺 `)`、
   缺 `:`，也要保留已识别括号的事实。`get =` 残头不锁形式，后续被接纳的 SET 仍有资格；残头占方向的规则不变。
2. 在 `consumeCloser` 前后区分真正匹配、被消费的错闭合及未消费的退出 token（`GdScriptParser.java:3080–3152`）。
   匹配或替换取实际 closer 的起点；恢复退出取首个不属于参数表的 token 起点，不把它吞入头部；遇真实换行止于该换行，
   合成 EOF 布局按物理源末端处理。不能用 `previous.endByte()` 抹掉 `set(   <caret>` 的尾空白。
   `retain` 成立时在 `parseIsolatedSuite` **之前**捕获真实冒号，避免 suite 推进后取错 `previous`。
3. `parseProperty` 的重复或混用形式分支不会调用正常的访问器解析。**拒收标记不受 `needIndent` 限制**：
   `parseProperty(true)` 的缩进块和 `parseProperty(false)` 的同行引用列表都可能进入此分支。仅对已识别的被拒块式 `get/set`，
   在 `drainUnexpectedPropertyAccessor` 入口标记紧接关键字的真实 `(`。不标记引用式目标、陌生项或被排空体内的调用。
   被拒头只排除实参回退，不开形参和体入口槽。
   `localParens` 回零的 `)` 或更早的头部退出只提供**最晚上界**（锚点结束原因另记为拒收上界，不是已匹配）；
   最迟止于硬换行/EOF，不使用整个排空结果的 `endByte`。三类括号独立计数，不能用来证明配对。若补全流已错闭合
   或截断，较早的终点优先，后来的上界不得重新配对、延长范围或弹出其他帧。保留原排空算法。
4. 引用式、局部变量、缺失属性缩进及同行非法块头（如 `var p: set(v): pass`）不授予新槽。
   只依赖解析器实际分派，不把 `set` / `get` 改为关键字。正常头与被拒头都不改变 §2.2 的发布、占位、锁形式及恢复归属。

**出口：** 在 `GdSyntaxAnchorTest` 按 §8 对照每个锚点的种类、字节、方向、结束原因和数量；单测残头虽无 AST 仍有括号、
完整头缺体仍有冒号、拒收头只有非调用标记。加入 `GdScriptParserRangeInvariantTest` 中被拒未闭头与健康兄弟的原始样例，
对照开关收集前后的 `variable.property`、`suite.body` 及 §4 的 R4a/R5a，不能引入新诊断或泄漏。

### P8. 在补全流消费事实，按两组交付

1. **参数表。** 在 `accept` 的 `isCalleeEnd` 回退之前赋予带标记的 `(` 专用访问器角色；区分 SET、GET 与被拒头。
   不复用普通 `SIGNATURE` 或假造函数帧。只有正常 SET 在 `(` 处执行一次 `openGap`，owner 和 entry 都是该 opener，
   种类为 `PARAMETER_NAME`。GET 与被拒头仅为非调用。SET 只绑定首个裸名字，不因 `,`、`...`、`:`、`:=` 或 `=` 开放
   更多形参、类型、推断初值或默认值槽，不进入 `RETURN_TYPE`。核对 `typeColonOwner`、`isParameterStart`、
   `isExpressionCloser`、`isPrimaryEnd`、`isCalleeEnd` 和 receiver 回扫，声明的 `)` 不作为调用结果或表达式接收者。
2. **括号退出。** `pushDelimiterFrame` 现默认开启多行；访问器应像解析器 `pushBracketedFrame(..., false, false, ...)`
   一样只继承布局。只在有效范围内按现有规则精确配对时写双向 `partner`，含拒收上界恰为真实配对 `)` 的情形。
   错闭合按替换处理，不写 `partner`；未消费 token 引发的恢复退出在该 token 起点截断（不含该点），由外层处理该 token。
   光标在 `)` 前、硬换行开始处和物理 EOF 仍在未填首槽范围内；显式反斜杠续行不算硬换行。
   到达访问器终点时须能定位仍活跃的所属帧，即使栈顶是子调用。尤其在 `accept` 判定是否抑制硬换行**之前**检查上界：
   对头内尚未闭合的所有子定界符及访问器本身先逐个写有效终点与包含性，再统一退栈并同步各类 opener 索引、缩进和类型状态。
   硬换行前的真实调用槽保留，换行后不再有效；不波及外层和已结束的帧。只弹栈不够，`enclosingParen` 会按历史 entry 的
   `isWithinEffectiveEnd` 回查。不得让远处 `)` 或 oracle 的推测配对延长已结束的范围。
3. **体入口。** 在带 `AccessorBodyColon` 的真实 `:` 上创建 `SUITE_START`，owner 用同次扫描中对应的访问器关键字索引，
   entry 用冒号索引，不能用已闭合的 `(`。用源序索引或固定长度头部的有界匹配确认 owner，不按每个冒号回扫整个属性。
   复用 `endPreviousGapAt`、`cursorGap`、硬停止和错误截断；无需扫描 body 或接管普通函数的生命周期。
4. **优先级。** 保持注释/字符串内部排除，类型、成员、已有名字和 AST 标识符优先；仅在无名字时查空槽，之后才是
   最内层真实调用。新空槽均返回光标处的 UTF-8 零宽替换区和空 receiver。不得在分析器末尾按文本改写 `UNKNOWN` 或 `CALL_ARGUMENT`。

**出口：** 先通过 §8 的参数与非调用组，再通过体入口、恢复与兼容组。`set(\n\tget: <caret>` 除分类外还要断言
前一 opener 的有效终点、无错误配对和 GET 的锚点，不能只靠更高优先级的 `SUITE_START` 掩盖泄漏。

### P9. 验证兼容性、复杂度与文档

- §8 的新槽经公开入口与“同一份锚点 + 空 AST”双路径验证。保留原 `CompletionContextAnalyzer.analyze(source, emptyAst(), offset)`
  和无锚点 `CompletionTokenStream` 的既有对照，不改旧期望。**无 AST 不等于无锚点**：裸 token 路径不承担新增访问器语法识别。
- 对 256、512、1024、2048 个连续属性分别构造健康头、残头后接 GET、重复项及正常调用混排。用计数器核对收集、冻结、读取
  随 token 和事实数线性增长，每个流的锚点读取位置不回退；不得对每个锚点另扫全文件或重解析。保留
  `GdCompletionContextTest:1111–1158` 每流 oracle 扫描至多一次、指定同排错闭合为零、receiver 步数 `2n..8n+8`、
  `hardStopScanSteps >= n` 和重复分析结果稳定的原有门槛，不把 receiver 门槛套在新计数器上。
- 实现与验证后才更新 `CompletionContext.Kind` 的 `///`、`doc/architecture-overview.md` §2 和
  `doc/godot-java-parser-implementation.md` §12，说明 SET 单参数、GET 无参数、同逻辑行体入口、恢复及无锚点边界。
  不改旧五值投影，不宣称编辑器已生成候选。保留 P0–P4 历史，新增实施记录与本次计划评审分开。

**出口：** §8 验收组与 §9 定向检查完成，无未解释的退化；按实际运行记录命中数、失败、跳过、环境阻塞和评审结果，
不以 §6 的历史通过数作为本轮证明。

## 8. 补全验收矩阵

以下用 `<caret>` 表示移除后的位置；除注明完整源码外，每段前置 `var p:\n\t`。同组变体分别测，不把光标标记传给解析器。

| 组              | 输入或变体                                                                                                                                                                   | 目标与反例                                                                                                                                        |
|----------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------|
| C2 首槽          | `set(<caret>`、`set( <caret>`、`set(<caret>)`、`set( <caret> ): pass`、`set ( <caret>  v ): pass`                                                                           | `PARAMETER_NAME`，包括 EOF、右括号前及尚未触及名字的空白                                                                                                       |
| C3 名字          | `set(<caret>value)`、`set(va<caret>lue)`、`set(value<caret>)`，各接 `: pass`                                                                                                 | `IDENTIFIER`，替换整个 `value`；`set(value <caret>): pass` 为 `UNKNOWN`                                                                             |
| C4 受限签名        | `get(<caret>`、`get(<caret>): pass`、`set(v, <caret>)`、`set(...<caret>)`、`set(v: <caret>)`、`set(v = <caret>)`、`set(v := <caret>)`                                         | `UNKNOWN`，非实参、非第二形参、非类型/初值槽；`set(v = f(<caret>))` 的内层仍是 `CALL_ARGUMENT`                                                                      |
| C5 体入口         | `get:`、`get():`、`set(v):` 后紧接光标或空格、tab 再接光标；分别接 EOF、换行及合法体、`# c\n\t\tpass`、两个空格再接 `pass`                                                                                | `SUITE_START`，与 `func f(v):` 同位置对照；`set(): <caret>`、`set(v]: <caret>` 不开槽                                                                    |
| C6 优先级         | `set(v): <caret>pass`、`set(v): <caret>x = 1`、`get: return self.na<caret>`、`set(v): f(<caret>)`                                                                          | 分别为 `UNKNOWN`（紧贴关键字）、`IDENTIFIER`、`MEMBER_ACCESS`（receiver 为 `self`）、`CALL_ARGUMENT`；另跑 C1                                                   |
| C7 边界          | `set(\n\t\t<caret>): pass`、`get:\n\t\t<caret>`、`set(v): pass <caret>`、`set(v): # <caret>c`、`set(v): § <caret>`                                                          | `UNKNOWN`；另测字符串内部、未闭字符串、词法错误前后。将参数或冒号后的换行改为显式反斜杠续行，空槽分别为 `PARAMETER_NAME`、`SUITE_START`                                                      |
| C8 恢复          | `set(\n\tget: <caret>`、`set(\n\tget(): <caret>`、`get =\n\tset(<caret>): pass`                                                                                           | 前两者 `SUITE_START`，后者 `PARAMETER_NAME`。再测 `set( <caret>\n\tget: return 1` 为 `PARAMETER_NAME`，后继 GET 内 `f(<caret>)` 是真实调用                      |
| C9 拒收          | `set(v): pass\n\tset(<caret>`、`get: return p\n\tget(<caret>): pass`、`get = read,\n\tset(<caret>`、`set(v): pass\n\tset(w): <caret>`                                      | 均 `UNKNOWN`。重复 SET 的同行体和缩进体内 `self.set(<caret>)` 均为 `CALL_ARGUMENT`；诊断及存活的第一项不变                                                              |
| C10 非访问器（完整源码） | `func f():\n\tset(<caret>)`、`func f():\n\tif obj.set(<caret>): pass`、`var p = set(<caret>)`、`var d = {set(<caret>): 1}`                                                 | 均 `CALL_ARGUMENT`；`var d = {set(v): <caret>}` 为 `IDENTIFIER`，`var p: <caret>` 为 `TYPE_POSITION`，`func set(<caret>): pass` 为 `PARAMETER_NAME` |
| C11 组合（完整源码）   | `class C:\r\n\tstatic var 量 := 0:\r\n\t\tset( <caret>): pass`、`var p: int = 0:\n\tget: return p\n\tset(v): <caret>`、`var p := {"k": func(): return 1}:\n\tset(<caret>)` | 分别为 `PARAMETER_NAME`、`SUITE_START`、`PARAMETER_NAME`。覆盖两种顺序、注解、含 emoji 的前置注释、中文参数、CRLF 与 LF                                                   |

**C4、C9 还要检查内部边界。** 下列为完整输入，字节位置不含 `<caret>`。分别断言解析器事实、带锚点的流及公开入口，
不能只看最终 `kind`。

- **C4 同行提前退出：** `var p:\n\tset(v = f(<caret>))`。外层 `(` 在字节 11，`effectiveEnd = 14`（`=` 起点，不含），
  `partner = -1`，末尾 `)` 不得补配。内层 `f()` 的 17、18 是正常双向配对，光标 18 为 `CALL_ARGUMENT`。
- **C9 同行拒收：** `var p: int: get = g, set(<caret>): pass`。光标 25 为 `UNKNOWN`，24 处 `(` 有拒收标记，
  26 处 `:` 无体入口事实。保留 GET 引用 `g` 和唯一 `parse.property.invalid_accessor`，不发布 SET。
- **C9 错闭合：** `var p:\n\tset(v): pass\n\tset(w]<caret>)`。第二个 `(` 在 25，排空计数到 28 才回零，但实际
  `effectiveEnd = 27`（`]` 起点），无 `partner`；28 处 `)` 仍未配对，光标为 `UNKNOWN`。
- **C9 嵌套退出：** `var p:\n\tset(v): pass\n\tset(f(\n\tget: return 1 `（末尾一个空格）。在 `f(` 后换行前为
  `CALL_ARGUMENT`，紧贴 `get:` 后、空格前为 `SUITE_START`，末尾为 `UNKNOWN`。25、27 处两个 opener 的有效终点
  均为 28（含换行前的光标），均无 `partner`。追加 `\n))` 后原三处结果不变，远处两个 `)` 也不能与它们配对；
  第一项 SET 和后继 GET 保留，另核对多余闭合符诊断。

逐字符输入和删除 `set(` 到 `set(value): pass`，验证正在输入与回删时的分类；再截断至每个合法 UTF-8 边界，检查终止、
范围与恢复。断言完整 `kind`、替换起止字节及零基行/字节列、receiver 有无及其范围。严格/容错对照沿用 §4；
合法体、缺体、拒收及词法错误分别检查，不从补全成功推断源码合法。

## 9. P5–P9 的检查命令与评审

在 §5 的环境逐组执行，新增类先建后运行。P5 先单跑 `GdAccessorCompletionTest` 固定失败差异，P6–P7 跑锚点与解析组，
P8 跑全部补全组，P9 对最终实现汇总相关组。核对每次生成的 XML 中的类名与用例数，不跨重复运行累加。

```bash
script/run-gradle-targeted-tests.sh --gradle-task :test --tests GdAccessorCompletionTest
script/run-gradle-targeted-tests.sh --gradle-task :test --tests GdSyntaxAnchorTest,GdScriptPropertyAccessorTest,GdScriptParserFacadeTest,GdScriptParserLineContinuationTest
script/run-gradle-targeted-tests.sh --gradle-task :test --tests GdScriptParserErrorRecoveryTest,GdScriptParserRecoveryBoundaryTest,GdScriptParserRangeInvariantTest,DiagnosticRecoveryFoundationTest
script/run-gradle-targeted-tests.sh --gradle-task :test --tests GdCompletionContextTest,GdAccessorCompletionTest,GdSyntaxAnchorTest,GdTokenizerTest.crlfNewlinesAreNormalized
./gradlew :explorer-web:generateJavaScript --no-daemon --info --console=plain
```

最后一条验证共用解析路径在 TeaVM 下仍能编译，不证明浏览器或编辑器候选行为。Web 当前只调用普通 `parse`；
如出现投影差异按 §5 复核，不扩展 Web 功能。沿用 §5 的串行构建、授权、每批文件上限和超范围处置规则，P4 的临时授权不延续。
实施时逐阶段记录最小输入、证据、修复与回归结果；由 `review-expert-a`、`review-expert-d` 并行独审，核实问题，
修订后交原评审复核。涉及全局恢复、AST 层次或协议重构的事项先报告并等待确认。

### 计划评审记录（仅文档）

首轮两位评审均要求补齐恢复验收。按 §8 的四个输入复核 0.8.1 JAR：

- A：同行混用的 SET 在 25 返回 `CALL_ARGUMENT`；`set(v = f(...))` 内层分类虽正确，外层 11 却与 19 配对。已补 P7 的同行分支与 C4/C9 结构断言。
- D：`set(w])` 的补全流已在 27 截断，排空计数却到 28 才归零，P7 明确后者仅为上界。嵌套样例中两个 opener 的终点均为 `-1`，
  GET 的 `return 1 ` 后仍为 `CALL_ARGUMENT`；追加远处 `))` 后两者甚至跨行配对。P8 和 C9 已要求同步截断并保留换行前真调用。

**计划复审：** `review-expert-a` 与 `review-expert-d` 均为 `APPROVE`，四项验收缺口已闭环，无待决阻塞。此结论仅针对方案，不代表 P5–P9 已实施或测试通过。

## 10. P5–P9 实施记录

### P5 公开入口基线

- [x] P5.1 新建 `GdAccessorCompletionTest` 覆盖 §8 的分类与 UTF-8 范围，含既有名字、真实调用及普通函数对照。
- [x] P5.2 在生产代码改动前单跑该类：111 项，37 通过，74 个预期失败，无错误或跳过。`set(<caret>` 实得 `CALL_ARGUMENT [12,12)`，`set(v): <caret>` 实得 `UNKNOWN [16,16)`，`set(\n\tget: <caret>` 实得 `CALL_ARGUMENT [19,19)`。函数体对照、现有名字及真实调用保持通过。失败断言保留至 P8，不作为功能通过记录。

P5 首审修订（A、D）：XML 显示 C11 首项和 `set(f(\n\tget:| return 1 ` 的断言失败后跳过余项；用 0.8.1 另测 `return 1 <caret>` 仍为 `CALL_ARGUMENT [44,44)`。改用 `assertAll` 使四个组合、两个恢复变体的各位置均实际执行；移除与参数化样例重复的两次调用。A 指出的 `set(v): ` 实测空体 `[15,15)`、`suite.body` 诊断 `[16,16)`，新增完整头、空体、宿主身份和严格入口断言。重跑 112 项：39 通过（含新增解析对照），73 个预期失败，错误/跳过均为零。

P5 复审：A、D 均为 `APPROVE`，确认预期失败已完整采集。

### P6 包内语法锚点通道

- [x] P6.1–P6.4 `SyntaxAnchor` 只声明字节位置和 token 类型，`SyntaxAnchors` 按源序冻结，预留位置待闭合后封口，按具体事实类型排除冲突。包内 `parseWithAnchors` 复用同一次解析，`finally` 释放收集器，补全流各自读取。

- [x] P6.5 两种测试事实同位置共存、冲突丢弃、冻结、独立游标、顺序复用、并发及诊断身份对照通过。锚点 11、属性 24、门面 12、续行 6、既有补全 1,084，共 1,137 项通过，无错误或跳过。真实访问器混排随 P7 接入。

P6 首审（D 通过，A 要求修订）：用 `f(x)` 字节 1 的真实 `(` 和两条同类测试事实（分别声称 `COLON`、`PARENTHESIS_OPEN`）复现先过滤类型会错误采信后一条。这是防御性输入，不是正常解析会发出冲突事实。改为同位同类先排冲突、再验 token 类型，不影响同位另一类事实。`GdSyntaxAnchorTest` 12 项全过。

P6 复审：A、D 均为 `APPROVE`。

### P7 访问器事实采集

- [x] P7.1–P7.4 真实参数 opener 先占位，按 `consumeCloser` 的匹配、替换、恢复、换行或物理 EOF 定界。完整缩进头进入 suite 前记录冒号。重复与混用（含同行列表）只记录首个参数表的拒收上界，不把体内调用当声明。

- [x] P7 验收：访问器实锚点与独立测试事实同位混排，验证 EOF/换行/恢复/错闭合、R4a/R5a、同行与缩进拒收。锚点 26、属性 24、门面 12、续行 6、错误恢复 267、边界 33、范围 12、恢复基础 18，共 398 项全过。

P7 首审（A 通过，D 要求修订）：深度保护专用非法样例 `"var p = " + "~".repeat(256) + ":\n\tset(v, w): pass"` 复现 `consumeCloser` 跳过多个 token 后，`MATCHED` 被误记在逗号 272 而非 `)` 的 275。`StructuralFrame` 标记本帧是否消费替代闭合符，采集改取结算后的 `previous` 或尚未消费的 `current`，不改恢复决策。补测匹配、错闭合、EOF、换行及子调用闭合，8 类 399 项全过。

P7 复审：A、D 均为 `APPROVE`。

### P8 补全流消费

- [x] P8.1–P8.2 使用独立非调用括号角色，仅正常 SET 首槽开放参数名；配对与恢复分开处理，硬换行前同步截断仍活跃的子定界符。参数与非调用组 9 个方法、50 项全过，包括 C4、C9 的内部配对及范围断言。

- [x] P8.3–P8.4 以真实冒号和关键字索引开启体入口，不改变分析器优先级。未闭 SET 的边界和后继 GET 的空槽各自断言；P5 全部目标转绿。补全组 1,233 项通过（访问器 121、原有 1,084、锚点 27、CRLF 1），失败、错误、跳过均为零。

P8 首审修订：

- A：`var p:\n\tset(v(<caret>))`、`set(v.<caret>)` 实得调用或成员，虽已识别声明参数，仍按普通名字回退。仅为形参声明处保留绑定角色，两例改为 `UNKNOWN`，体内 `v()`、`v.` 及 `set(v = f(<caret>))` 仍正确。
- D：`var p:\n\toops[\n\tget:\n\t\t<caret>` 实得 `SUITE_START`；换成 `oops(`，`get: return 1 <caret>` 仍误报实参。主解析器已进入同级访问器，补全流仍继承已排空项的多行状态。在真实头锚点处截止遗留帧，换行后均为 `UNKNOWN`，同行及显式续行仍为 `SUITE_START`。复测 1,236 项通过。

P8 第一次复审修订（A、D）：

- `var p:\n\tset(match(<caret>))` 和 `set(PI.<caret>)` 仍误报调用和成员；`when`、`TAU`、`NAN`、`INF` 同样可作声明名。按解析器的标识符集合判定绑定。七类名字均检查声明、紧邻调用/点号和体内表达式。
- `var p:\n\toops(a.\n\tge<caret>t: pass` 仍返回 `MEMBER_ACCESS`，`oops(var\n\tget: <caret>` 返回 `TYPE_POSITION`。再用 `oops(foo is`、`oops(var x:` 复现关键字自身继承类型状态。截断处登记硬边界，同时清除已扫描关键字的旧分类。前两例分别为 `IDENTIFIER`（无 receiver）和 `SUITE_START`，补全组 1,243 项全过。

P8 第二次复审：A、D 均为 `APPROVE`，确认绑定名字与跨行恢复问题均已解决。

### P9 验收与文档

- [x] P9.1 `GdAccessorCompletionTest` 137 项全过。用相同预期逐一核对公开入口和同源锚点 + 空 AST，逐字符输入再回删 `set(` 至 `set(value): pass`；四组含 emoji、中文、CRLF、残头和错闭合的输入在每个完整码点处截断，检查范围、诊断、恢复归属与 AST 包络。C9 追加 `\n))` 时 SET、GET 均保留，额外 `parse.unexpected_closer` 在 `[45,46)`。

- [x] P9.2 锚点组 31 项及原 oracle、receiver 门槛 2 项全过，未改原门槛。计数范围是锚点写入（含占位和封口）、冻结时的源序检查、按 token 查找时的事实访问，不是整个解析器的运行时间。实测 256、512、1,024、2,048 个连续属性，每个流的读取位置只向前移动，同位置可重复查询不同种类。四组在 2,048 个属性时的计数如下：

| 输入 | 写入 | 冻结检查 | 读取 | 流条目 |
|---|---:|---:|---:|---:|
| 完整 SET、GET | 8,192 | 6,144 | 20,478 | 34,817 |
| 残缺 SET 后接 GET | 6,144 | 4,096 | 14,334 | 26,625 |
| 重复 SET 内调用未闭合 | 12,288 | 8,192 | 28,670 | 45,057 |
| 正常 `get()`、`set(v)` 与成员调用混排 | 12,288 | 8,192 | 32,765 | 63,489 |

每组 4 档均满足写入至多两次/事实、源序检查一次/事实、读取不超过两倍事实数加流条目数；混排组四档读取依次为 4,093、8,189、16,381、32,765。上述 16 个补全流的 oracle 扫描均为 0。

- [x] P9.3 已按实测更新 `CompletionContext.Kind` 的 API 注释、`architecture-overview.md` §2 与 `godot-java-parser-implementation.md` §12，明确补全与候选生成、空 AST 与无锚点的区别。未改公开分类或五值迁移投影。

- [x] P9.4 按 §9 串行执行三组并逐次核对 XML：锚点/属性/门面/续行 73 项，错误恢复/边界/范围/基础 330 项，补全/锚点/CRLF 1,253 项（原补全 1,084、访问器 137、锚点 31、CRLF 1）。扣除两组重复的锚点 31 项，共 11 类 1,625 项，失败、错误、跳过均为 0。

- [x] P9.5 `:explorer-web:generateJavaScript` 实际执行成功，TeaVM 编译 444 个类、4,114 个方法。仅验证 Web 共用解析路径，不代表浏览器或编辑器生成了候选。IDE 检查和格式化曾超时，恢复后复查变更的 Java 文件未报错误。

P9 首审修订：

- A、D：恢复专例 `var p:\n\tset(v %灯.na<caret>`、`var p:\n\tset(v %Child.na<caret>` 的 receiver 实为 `[15,18)` 和 `[15,20)`，都少了 `%`。参数表在 `%` 前退出，但回扫把形参当成取模左操作数。回扫现在识别绑定角色；两例公开入口复测为 `[14,18)`、`[14,20)`，空 AST 路径也通过。`set(v): v % 灯.na<caret>` 的 receiver 仍仅为 `灯`。
- A：冻结检查次数与事实数完全相等只是当前实测值，不是行为要求。压力测试约束线性上限；另测 `f(x)` 的字节 1、0 逆序事实不能交付。
- D：C9 同行 `var p: int: get = g, set(<caret>): pass` 原仅检查锚点和分类，补测流中 24、25 双向配对、终点含 25，且参数与冒号均无槽。原 `f(x)` 在 0 的两个错误类型事实会先触发冲突，改用单个错误 `COLON` 来独立检验类型过滤，1 处仍覆盖同类冲突与异类共存。

复测补全组 1,257 项（原补全 1,084、访问器 140、锚点 32、CRLF 1），含原性能门槛。与不受此次回扫修订影响的解析、恢复组按类去重后共 11 类 1,629 项，失败、错误、跳过均为 0。

P9 复审：`review-expert-a`、`review-expert-d` 均为 `APPROVE`。修订后 TeaVM 再次实际编译成功（444 个类、4,114 个方法）。P5–P9 全部完成，无待确认的架构调整或未解决的阻塞项。
