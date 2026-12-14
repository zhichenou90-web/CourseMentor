# 第10章 迭代器、生成器与现代 Python 特性

## 10.1 可迭代对象与迭代器协议

### 核心概念与背景

在 Python 中，`for x in obj:` 不仅能遍历列表和字符串，还能遍历文件、字典视图、`range` 和自定义集合。支撑这种统一遍历能力的底层契约就是**迭代器协议（Iterator Protocol）**。分清**可迭代对象（Iterable）**与**迭代器（Iterator）**，是理解惰性计算与流式处理的关键一步。

### Iterable 与 Iterator 的严格区分

| 概念 | 需实现的方法 | 核心特征与寿命 |
| --- | --- | --- |
| 可迭代对象（Iterable） | `__iter__(self)`（或序列 `__getitem__`） | 每次调用 `iter(obj)` 都能返回一个**全新的迭代器**，可反复遍历多次（如 `list`、`str`、`dict`） |
| 迭代器（Iterator） | `__iter__(self)`（返回 `self`）且 `__next__(self)` | 记住当前迭代游标，调用 `next(it)` 返回下一个元素；耗尽时抛出 `StopIteration`，**只能单向遍历一次** |

### for 循环的底层执行流程

当你写下 `for item in container:` 时，Python 解释器实际按以下步骤运行：
1. 先自动调用 `it = iter(container)` 获取一个迭代器对象；
2. 反复调用 `next(it)` 取出元素绑定到 `item` 并执行循环体；
3. 当 `next(it)` 抛出 `StopIteration` 异常时，循环优雅捕获并正常结束。

```python
class Countdown:
    """自定义迭代器类：从 start 倒数至 1。"""

    def __init__(self, start):
        self.current = start

    def __iter__(self):
        return self

    def __next__(self):
        if self.current <= 0:
            raise StopIteration
        value = self.current
        self.current -= 1
        return value


cd = Countdown(3)
print("首次遍历:", list(cd))
print("耗尽后再次遍历:", list(cd))  # 迭代器是一次性的

# 手动模拟 for 循环底层步进
it = iter([10, 20])
print("手动 next:", next(it), next(it), next(it, "已耗尽"))
# 输出:
# 首次遍历: [3, 2, 1]
# 耗尽后再次遍历: []
# 手动 next: 10 20 已耗尽
```

### 常见误区与排错指南

- **把迭代器传给两层逻辑或遍历两次**：例如用 `it = iter(data)` 遍历完第一遍后，紧接着又拿同一个 `it` 算 `len(list(it))` 或做第二遍过滤，结果发现全是空的。若一个容器需要支持多次遍历，应让容器类的 `__iter__` 每次返回一个**新的独立迭代器对象**，而不是让容器自身兼具迭代器。
- **直接对无默认值的已耗尽迭代器调用 `next(it)`**：会触发 `StopIteration`。传入第二个参数 `next(it, default)` 可在耗尽时安全返回默认值。

### 本节要点小结

1. 可迭代对象实现 `__iter__`，迭代器同时实现 `__iter__` 和 `__next__`（所有迭代器都是可迭代对象，反之未必）。
2. `for` 循环本质是 `iter()` 获取迭代器后不断 `next()` 直至捕获 `StopIteration`。
3. 迭代器是有状态且一次性的单向游标。

---

## 10.2 生成器函数与生成器表达式

### 核心概念与背景

手写带有 `__iter__`、`__next__` 和状态变量的迭代器类代码往往比较繁琐。Python 提供了更优雅的语法糖——**生成器（Generator）**，让我们只用普通函数的写法就能自动生成符合迭代器协议的惰性数据流。

当处理百万级日志行或无限数学序列时，生成器按需“生产一个、消费一个”，内存占用接近 $O(1)$，而无需把全部数据预先塞进列表。

### yield 机制与生成器表达式

1. **生成器函数**：函数体中只要出现 **`yield`** 关键字，它就不再是普通函数，而是一个生成器函数。调用它时**不会立即执行函数体代码**，而是返回一个生成器对象；每调用一次 `next()`，函数执行到下一个 `yield` 语句就暂停并“吐出”该值，同时冻结保留所有局部变量状态；下次 `next()` 时从上次暂停的下一行继续运行！
2. **生成器表达式**：语法与列表推导式几乎相同，只是把外层的方括号 `[]` 换成圆括号 `()`。
3. **`yield from sub_iterable`**：Python 3.3+ 语法，用于在生成器内部直接把另一个可迭代对象或子生成器的元素逐一委派产出，替代手动内层 `for` 循环。

```python
import sys

def fibonacci(limit):
    """生成不超过 limit 项的斐波那契数列。"""
    a, b = 0, 1
    for _ in range(limit):
        yield a
        a, b = b, a + b


def flatten_batches(batches):
    """使用 yield from 扁平化嵌套批次。"""
    for batch in batches:
        yield from batch


print("前 6 项斐波那契:", list(fibonacci(6)))
print("扁平化:", list(flatten_batches([[1, 2], [3, 4]])))

# 内存占用对比：列表 vs 生成器表达式
big_list = [i * 2 for i in range(100_000)]
big_gen = (i * 2 for i in range(100_000))
print("列表对象字节数:", sys.getsizeof(big_list), "| 生成器对象字节数:", sys.getsizeof(big_gen))
# 输出:
# 前 6 项斐波那契: [0, 1, 1, 2, 3, 5]
# 扁平化: [1, 2, 3, 4]
# 列表对象字节数: 800984 | 生成器对象字节数: 200
```

### 常见误区与排错指南

- **在生成器函数中同时用 `return value` 以为能把最后一个值 `yield` 出去**：在生成器里执行 `return` 会直接触发 `StopIteration`，普通 `for` 循环并不会读取到 `return` 携带的值。所有需要产出的结果都应使用 `yield`。
- **调用生成器函数 `g = fibonacci(5)` 后期望立刻执行里面的 `print` 或校验逻辑**：在首次 `next(g)` 或进入 `for` 循环前，生成器函数体一行都不会运行！如果参数校验需要调用瞬间立刻报错，应把生成器逻辑拆到内层助手函数中，外层普通函数先做校验再返回内层生成器。

### 本节要点小结

1. 包含 `yield` 的函数称为生成器函数，它通过暂停并保存局部帧状态实现惰性求值。
2. 生成器表达式 `(expr for x in iter)` 仅占极小常数级内存，适合直接传给 `sum()`、`any()`、`all()` 等聚合函数。
3. `yield from` 能简洁优雅地串联委派嵌套子生成器或可迭代对象。

---

## 10.3 上下文管理器协议与 contextlib

### 核心概念与背景

在 7.1 节中我们学习了用 `with open(...) as f:` 自动关闭文件。实际上 `with` 语句并不是文件对象的特权，而是 Python 提供的一套通用资源管理协议——**上下文管理器（Context Manager）**。无论是数据库连接、线程锁、临时目录、计时器还是事务回滚，只要实现了上下文管理器协议，都能用 `with` 自动完成“进入前申请资源、离开后（无论是否异常）可靠清理”。

### 协议双写法：类实现 vs @contextlib.contextmanager

1. **基于类协议实现**：定义 `__enter__(self)`（进入 `with` 时运行，返回值绑定到 `as` 后的变量）和 `__exit__(self, exc_type, exc_val, exc_tb)`（离开 `with` 时运行；若无异常三个参数全为 `None`；若返回 `True` 则表示吞掉该异常，通常返回 `False`/`None` 让异常正常传播）。
2. **基于装饰器 `@contextlib.contextmanager`（推荐简洁写法）**：写一个只 `yield` 一次的生成器函数：`yield` 之前是进入逻辑，`yield` 产出的值赋给 `as` 变量，`finally:` 块内的代码则是必定执行的退出清理逻辑！

```python
import time
from contextlib import contextmanager

@contextmanager
def step_timer(task_name):
    """测量代码块执行耗时的轻量上下文管理器。"""
    start = time.perf_counter()
    print(f"[开始] {task_name}")
    try:
        yield  # 控制权交回 with 缩进块
    finally:
        elapsed_ms = (time.perf_counter() - start) * 1000
        print(f"[结束] {task_name}，耗时 {elapsed_ms:.2f} ms")


with step_timer("列表求和运算"):
    total = sum(range(10_000))
    print("计算结果:", total)
# 输出（耗时数值依运行环境微幅波动）:
# [开始] 列表求和运算
# 计算结果: 49995000
# [结束] 列表求和运算，耗时 0.xx ms
```

### 常见误区与排错指南

- **在 `@contextmanager` 函数中忘记用 `try ... finally:` 包裹 `yield`**：如果 `with` 语句块内部抛出了异常，且生成器里没写 `try ... finally:`，那么 `yield` 后面的清理代码将根本不会执行！释放锁或关闭连接必须放进 `finally:`。
- **把上下文管理器误当成可以吞异常而忘记在 `__exit__` 返回值留空**：绝大多数上下文管理器的职责是“清理资源而非掩盖错误”，正常让 `__exit__` 返回 `None`（假值）以保留异常传播，只有明确设计用于忽略预期错误的管理器（如标准库 `contextlib.suppress(FileNotFoundError)`）才抑制异常。

### 本节要点小结

1. 上下文管理器协议由 `__enter__` 和 `__exit__` 组成，保证无论正常完成还是发生异常都能执行清理。
2. 使用 `@contextlib.contextmanager` 配合 `try ... yield ... finally` 是编写自定义资源管理器的最简洁方式。
3. 忽略已知可忽略异常时，标准库提供的 `contextlib.suppress(...)` 比写空 `try-except-pass` 更清晰优雅。

---

## 10.4 类型注解与静态类型检查基础

### 核心概念与背景

动态类型让 Python 起步非常灵活，但在多人协作的大型项目里，看一个函数签名 `def process(data, cfg):` 往往不知道 `data` 究竟是列表、字典还是字符串。自 Python 3.5 引入并在 3.9～3.12 持续现代化的**类型注解（Type Hints）**允许开发者在变量、函数参数与返回值上明确标注预期类型。

**最核心原则**：Python 官方解释器在**运行时默认不会强制检查或拦截类型注解错误**！类型注解主要服务于三大目标：提升代码自文档可读性、增强 IDE 智能补全与重构准确度、配合静态检查器（如 `mypy` 或 `pyright`）在运行前提前发现类型隐患。

### 现代 Python 3.10+ 常用类型注解语法

自 Python 3.9 起内置容器可直接写泛型（`list[int]` 无需再导入 `typing.List`），自 Python 3.10 起联合类型可直接用竖线 `|` 书写（`int | None` 无需再导入 `typing.Optional`）：

| 场景 | 现代写法（Python 3.10+） | 说明 |
| --- | --- | --- |
| 变量与参数/返回值 | `count: int = 0`、`def greet(name: str) -> str:` | 冒号后写变量/参数类型，`->` 后写返回值类型 |
| 列表与字典泛型 | `scores: list[float]`、`index: dict[str, int]` | 清晰标明容器内部元素的类型 |
| 联合与可选类型 | `user_id: int | None = None` | 表示值可能是 `int` 或 `None`（旧写法为 `Optional[int]`） |
| 任意可调用函数 | `from collections.abc import Callable` | 如 `fn: Callable[[int, int], bool]` |
| 结构化固定键字典 | `from typing import TypedDict` | 精确描述每个字段键名与值类型 |

```python
from typing import TypedDict

class CourseSummary(TypedDict):
    """描述课程摘要字典的预期字段结构。"""

    title: str
    hours: int
    published: bool


def calc_pass_rate(scores: list[float], threshold: float = 60.0) -> float:
    """计算成绩列表中达到及格线的人数比例。"""
    if not scores:
        return 0.0
    passed = sum(1 for s in scores if s >= threshold)
    return passed / len(scores)


course: CourseSummary = {"title": "Python基础", "hours": 60, "published": True}
rate: float = calc_pass_rate([72.0, 55.0, 91.5, 88.0])
print(f"《{course['title']}》及格率: {rate:.1%}")
print("函数运行时注解元数据:", calc_pass_rate.__annotations__)
# 输出:
# 《Python基础》及格率: 75.0%
# 函数运行时注解元数据: {'scores': list[float], 'threshold': <class 'float'>, 'return': <class 'float'>}
```

### 常见误区与排错指南

- **误以为写了 `age: int` 运行时传字符串就会自动报错或自动强转**：Python 运行时既不会把 `"18"` 自动转成 `18`，也不会拦截 `calc_pass_rate(["abc"])`。运行时参数校验仍需靠代码逻辑（如 `isinstance` 或 Pydantic 等库）完成，静态检查靠开发阶段运行 `mypy` 完成。
- **在旧版 Python 3.8 中直接使用 `list[int]` 或 `int | str`**：若项目还需兼容 Python 3.8/3.9，需在文件首行写 `from __future__ import annotations` 或使用 `typing` 模块中的兼容写法；Python 3.10+ 则无需顾虑。

### 本节要点小结

1. 类型注解在运行时不强制约束行为，主要用于提升可读性、IDE 提示与静态类型检查（`mypy`/`pyright`）。
2. Python 3.10+ 推荐直接使用内置泛型 `list[T]`、`dict[K, V]` 与管道联合语法 `T | None`。
3. 需要对外部不可信数据进行运行时强制校验时，应结合显式检查逻辑或专用验证库。

---

## 10.5 常用高阶容器与迭代工具

### 核心概念与背景

在解决计数统计、双向队列、分组聚合和组合排列等问题时，如果全部只靠原生 `list` 和 `dict` 从零实现，代码不仅啰嗦而且容易踩性能坑。Python 标准库中的 **`collections`**（专业容器类型）和 **`itertools`**（高性能 C 级惰性迭代积木）提供了现成、优雅且高效的标准方案。

### collections 核心容器速查

| 容器类 | 解决的痛点 | 典型用法 |
| --- | --- | --- |
| `Counter` | 一行统计任意可迭代对象的频次，支持 Top-N 排名 | `Counter(words).most_common(3)` |
| `defaultdict(factory)` | 键不存在时自动调用工厂函数（如 `list`、`int`）创建默认值 | `groups[key].append(val)` 告别 `if key not in d:` |
| `deque(maxlen=...)` | 双端队列，左右两端追加与弹出均为 $O(1)$；支持定长滑动窗口 | `q.appendleft(x)`、`q.popleft()` |
| `namedtuple` | 轻量不可变具名元组（3.7+ 复杂模型更推荐 `@dataclass(frozen=True)`） | `Point = namedtuple("Point", ["x", "y"])` |

### itertools 高频迭代积木

| 工具函数 | 核心功能 | 返回形态 |
| --- | --- | --- |
| `itertools.chain(a, b, ...)` | 无拷贝串联多个可迭代对象逐一遍历 | 惰性迭代器 |
| `itertools.islice(it, start, stop)` | 对不能直接 `[a:b]` 下标切片的迭代器或生成器执行切片 | 惰性迭代器 |
| `itertools.product(a, b)` | 计算多个序列的笛卡尔积（替代多层嵌套 `for`） | 惰性元组迭代器 |
| `itertools.combinations(it, r)` | 生成不放回、不区分顺序的 $r$ 元组合 | 惰性元组迭代器 |

```python
from collections import Counter, defaultdict, deque
from itertools import chain, combinations, islice

# 1. Counter 词频与 Top-N 统计
tags = ["python", "rag", "python", "oop", "rag", "python"]
print("词频 Top2:", Counter(tags).most_common(2))

# 2. defaultdict 按首字母分组
grouped = defaultdict(list)
for word in ["apple", "ant", "banana", "book"]:
    grouped[word[0]].append(word)
print("按首字母分组:", dict(grouped))

# 3. deque 定长滑动窗口（只保留最近 3 条操作）
recent = deque(maxlen=3)
for step in [1, 2, 3, 4]:
    recent.append(step)
print("最近 3 条记录:", list(recent))

# 4. itertools 串联切片与组合生成
merged_preview = list(islice(chain([1, 2], (x * 10 for x in range(3, 6))), 4))
pairs = list(combinations(["A", "B", "C"], 2))
print("串联前4项:", merged_preview, "| 两两组合:", pairs)
# 输出:
# 词频 Top2: [('python', 3), ('rag', 2)]
# 按首字母分组: {'a': ['apple', 'ant'], 'b': ['banana', 'book']}
# 最近 3 条记录: [2, 3, 4]
# 串联前4项: [1, 2, 30, 40] | 两两组合: [('A', 'B'), ('A', 'C'), ('B', 'C')]
```

### 常见误区与排错指南

- **访问 `defaultdict` 中不存在的键做只读查询**：如果你写 `if key in d:` 没事；但如果你直接读取 `val = d[missing_key]`，**哪怕只是想看看它存不存在，`defaultdict` 也会自动把该键连带空默认值插入字典中**！只读探查依然应该写 `if key in d:` 或 `d.get(key)`。
- **对未排序数据直接调用 `itertools.groupby()`**：`groupby` 仅把**相邻**的相同键值归为一组（类似 Unix `uniq`），如果不先按相同的分组键 `sorted()` 排序，相同键但分散在不同位置的元素会被拆成多组。

### 本节要点小结

1. 频次统计用 `Counter`，分组聚合用 `defaultdict`，双端队列和定长滑动窗口用 `deque`。
2. `itertools.chain`、`islice`、`product`、`combinations` 以惰性迭代方式大幅简化复杂遍历与组合逻辑。
3. 使用 `defaultdict` 做只读存在性判断时应使用 `in` 或 `.get()`，避免意外写入空键。
