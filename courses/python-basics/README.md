# 《Python 程序设计基础》教材资产说明与上线操作指引

## 目录结构

本目录存放《Python 程序设计基础》正式教学版完整 Markdown 教材及配套课程目录与题库清单：

- `course-outline.json`：课程结构定义（12 章、54 个知识点，与教材一二级标题一一对应）
- `chapters/00-前言与编写说明.md`：教材前言、学时建议、规范说明与原创授权声明
- `chapters/01-第1章-Python基础与开发环境.md` ～ `chapters/12-第12章-综合项目实战与进阶指南.md`：分章编写的 12 章完整正文
- `Python程序设计基础.md`：由脚本自动合并生成的整本完整单文件教材（可直接用于整本上传）
- `Python程序设计基础-配套题库.csv`：配套 108 道正式纯文本单选题（覆盖全部 12 章 54 个知识点，每知识点 2 题），符合 CourseMentor 管理端 CSV 批量预检导入规范

---

## 更新合并与质量校验

### 1. 教材合并与切分验证

修改任意分章 `.md` 文件后，在 `ai-service` 虚拟环境下执行项目根目录的合并与校验脚本：

```powershell
cd d:\CourseMentor\ai-service
uv run python ..\scripts\build_and_verify_python_textbook.py
```

脚本将完成以下操作：
1. 重新合并 `chapters/00` ～ `12` 为 `Python程序设计基础.md`，并自动生成全书导航目录；
2. 校验全书标题结构与 `course-outline.json` 一致性及总大小限制；
3. 校验不含禁用原生 HTML 标签/注释及未闭合代码块；
4. 对全书 Python 代码块进行 `ast.parse` 语法校验，并在隔离临时目录执行可独立运行的示例；
5. 调用 CourseMentor 内置 `paginate_text` 与 `generate_chunks_from_markdown` 真实模拟入库切分与自动质检，确认无 `ERROR`、无 `SHORT_CONTENT` 且目录自动匹配率达标。

### 2. 配套题库 CSV 校验与跨环境 ID 重映射

验证 `Python程序设计基础-配套题库.csv` 的格式合规性、去重及与数据库课程目录归属一致性：

```powershell
cd d:\CourseMentor\ai-service
uv run python ..\scripts\verify_python_question_bank_csv.py --verify-db-course 139
```

若部署至新数据库环境且课程重建后生成了新的章节和知识点自增 ID，可一键按标题自动重映射生成适配新库的 CSV：

```powershell
cd d:\CourseMentor\ai-service
uv run python ..\scripts\verify_python_question_bank_csv.py --remap-course-id <新课程ID> --output ..\data\local\python-basics\Python程序设计基础-配套题库-prod.csv
```

---

## CourseMentor 管理后台上线步骤

1. **创建课程与目录**：
   - 登录管理后台，进入「课程管理」新建课程《Python 程序设计基础》；
   - 对照 `course-outline.json` 依次创建 12 个章节与 54 个知识点（保持标题与 JSON 一致，确保切分时自动归类精准命中）。
2. **上传教材与转换入库**：
   - 进入「资料管理」，选择《Python 程序设计基础》，上传 `Python程序设计基础.md`（来源类型填写 `自编教材`，记录原创授权说明）；
   - 按上线需求勾选资料访问与外部处理授权，提交后等待 `.md` 直通生成标准 Markdown 审校稿（或触发 `CONVERT_MD`）；
   - 在 Markdown 审校台预览排版后，发起「按标准 Markdown 切分」（`RECHUNK`）。
3. **审核切片、索引与发布**：
   - 查看切分结果与自动质检状态（确认无阻断级错误）；
   - 一键批量批准并通过「索引构建」（`INDEX`）写入 Chroma 与 BM25 语料，待两路就绪后发布资料版本与课程。
4. **导入并发布配套正式题库**：
   - 进入「题库管理」，选择《Python 程序设计基础》；
   - 点击「CSV 批量导入预检」，上传 `Python程序设计基础-配套题库.csv`（若目标环境课程 ID 与当前默认绑定不同，先使用 `--remap-course-id` 导出新 CSV）；
   - 核查预检结果（应为有效 108 行、错误 0、重复 0），点击「确认写入草稿」后依次完成审核批准与发布。
5. **上线后检索与闭环验证**：
   - 在后台「知识库管理 → 检索测试」或学生端课程学习空间中，针对核心概念、代码辨析、易错点等典型问题验证问答命中、引用出处与跨课程隔离效果；
   - 在学生端进入「在线练习」作答并提交，验证自动判分、错题归档、学情统计与学习计划生成全链路闭环。
