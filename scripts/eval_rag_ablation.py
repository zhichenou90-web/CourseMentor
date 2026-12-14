"""毕业论文 RAG 24 题消融对照与 4 组跨课程隔离自动化评测脚本（完全自编原创语料，隔离运行不污染主库）。"""

import asyncio
import json
import math
import shutil
import statistics
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "ai-service"))

import chromadb
import httpx
from rank_bm25 import BM25Okapi

from app.agent_graph import AgentDeps, _call_dashscope_chat, run_agent_execution
from app.config import settings
from app.rag_index import embed, embedding_endpoint, tokenize
from app.rag_retrieval import (
    BM25_TOP_K,
    EVIDENCE_LIMIT,
    PROTECTED_TOP_K,
    RERANK_INPUT_LIMIT,
    VECTOR_TOP_K,
    RecallHit,
    _interleave_sub_hits,
    _rerank_candidates,
    fuse_candidates,
    select_final_evidence,
    split_sub_queries,
)

# 论文消融对比锁定 Top-4 口径（Hit@4 / MRR@4），与当前在线生产默认上限 EVIDENCE_LIMIT 区分统计。
EVAL_TOP_K = 4

# 主课程《数据结构与算法》18 条自编原创知识切片（覆盖线性表、栈和队列及 C 代码标识与图示说明）
DS_CHUNKS = [
    {"chunkId": "101", "courseId": "1", "versionId": "10", "title": "2.1 顺序表定义与随机存取", "kind": "TEXT", "page": 1,
     "content": "顺序表采用连续内存单元存放线性表元素，支持随机存取。已知首地址与元素大小时，按位序查找第 i 个元素的时间复杂度为 O(1)。"},
    {"chunkId": "102", "courseId": "1", "versionId": "10", "title": "2.1 顺序表插入与删除复杂度", "kind": "TEXT", "page": 2,
     "content": "顺序表在第 i 个位置插入或删除元素时需移动后续元素，平均移动 n/2 个元素，时间复杂度为 O(n)，按值查找时间复杂度亦为 O(n)。"},
    {"chunkId": "103", "courseId": "1", "versionId": "10", "title": "2.1 InitList 顺序表初始化代码", "kind": "TEXT", "page": 3,
     "content": "C 语言动态顺序表初始化函数 InitList(SqList &L) 通过 malloc 分配 L.elem 数组空间，并将 L.length 置为 0，L.listsize 设为初始容量 MAXSIZE。"},
    {"chunkId": "104", "courseId": "1", "versionId": "10", "title": "2.2 单链表结构与指针插入", "kind": "TEXT", "page": 4,
     "content": "单链表结点包含数据域 data 和指针域 next，不要求物理地址连续。已知前驱指针 p 时，插入新结点 s 执行 s->next = p->next; p->next = s; 时间复杂度为 O(1)。"},
    {"chunkId": "105", "courseId": "1", "versionId": "10", "title": "2.2 单链表按位序查找与头结点", "kind": "TEXT", "page": 5,
     "content": "单链表不支持随机存取，按位序查找第 i 个结点必须从头指针 head 顺链遍历，时间复杂度为 O(n)。引入头结点可使首元结点与普通结点的插入删除操作统一，无需特殊判空。"},
    {"chunkId": "106", "courseId": "1", "versionId": "10", "title": "2.2 单链表头插法与原地逆置", "kind": "TEXT", "page": 6,
     "content": "头插法每次将新结点插入头结点之后，生成序列与输入顺序相反，利用头插法可在 O(n) 时间与 O(1) 辅助空间内实现单链表原地逆置。"},
    {"chunkId": "107", "courseId": "1", "versionId": "10", "title": "图 2.1 单链表插入指针修改示意图", "kind": "FIGURE", "page": 7,
     "content": "【图题】图 2.1 单链表插入指针修改示意图【结构说明】前驱结点 p 原本通过 p->next 指向后继结点 q。插入新结点 s 时必须先连后断：第 1 步令 s->next 指向 q（即 p->next），第 2 步再令 p->next 指向 s；若颠倒顺序会丢失后继链表地址。"},
    {"chunkId": "108", "courseId": "1", "versionId": "10", "title": "2.3 双向链表与循环链表", "kind": "TEXT", "page": 8,
     "content": "双向链表每个结点有 prior 和 next 两个指针，支持 O(1) 找到前驱。带尾指针 rear 的循环单链表可在 O(1) 时间内访问表尾和表头 rear->next，合并两个循环链表只需 O(1)。"},
    {"chunkId": "109", "courseId": "1", "versionId": "10", "title": "2.3 双向链表删除结点代码", "kind": "TEXT", "page": 9,
     "content": "在双向链表中删除结点 p 的核心 C 代码为 p->prior->next = p->next; p->next->prior = p->prior; free(p); 操作仅修改两个相邻结点的指针域，时间复杂度为 O(1)。"},
    {"chunkId": "110", "courseId": "1", "versionId": "10", "title": "3.1 栈的定义与后进先出特性", "kind": "TEXT", "page": 10,
     "content": "栈是只允许在一端（栈顶 top）进行插入和删除操作的受限线性表，遵循后进先出（LIFO）原则。n 个不同元素进栈的合法出栈序列总数等于卡特兰数 C(2n,n)/(n+1)。"},
    {"chunkId": "111", "courseId": "1", "versionId": "10", "title": "3.1 顺序栈与共享栈判满", "kind": "TEXT", "page": 11,
     "content": "顺序栈用数组存储，初始 top=-1 时入栈先 ++top 再赋值；共享栈让两个栈分别从数组两端 0 和 MAXSIZE-1 相向增长，当 top0 + 1 == top1 时发生栈满溢出，可提高空间利用率。"},
    {"chunkId": "112", "courseId": "1", "versionId": "10", "title": "3.1 链栈结构与入栈出栈", "kind": "TEXT", "page": 12,
     "content": "链栈通常采用不带头结点的单链表实现，表头即栈顶，入栈和出栈都在链头进行，时间复杂度均为 O(1)，且在内存充足时不存在上溢问题。"},
    {"chunkId": "113", "courseId": "1", "versionId": "10", "title": "3.1 栈的应用：括号匹配与后缀表达式", "kind": "TEXT", "page": 13,
     "content": "栈常用于括号匹配检验、中缀转后缀（逆波兰）表达式求值以及函数递归调用栈帧保存。遇左括号入栈，遇右括号弹出栈顶比对，扫描结束栈空则匹配成功。"},
    {"chunkId": "114", "courseId": "1", "versionId": "10", "title": "3.2 队列定义与先进先出特性", "kind": "TEXT", "page": 14,
     "content": "队列是只允许在队尾 rear 插入、在队头 front 删除的受限线性表，遵循先进先出（FIFO）原则，常用于广度优先搜索 BFS 和缓冲区任务调度。"},
    {"chunkId": "115", "courseId": "1", "versionId": "10", "title": "3.2 循环队列判空、判满与长度公式", "kind": "TEXT", "page": 15,
     "content": "顺序队列易出现假溢出，循环队列通过取模复用空间。牺牲一个单元时，队空条件为 Q.front == Q.rear，队满条件为 (Q.rear + 1) % MAXSIZE == Q.front，队内元素个数为 (Q.rear - Q.front + MAXSIZE) % MAXSIZE。"},
    {"chunkId": "116", "courseId": "1", "versionId": "10", "title": "图 3.2 循环队列牺牲单元判满示意图", "kind": "FIGURE", "page": 16,
     "content": "【图题】图 3.2 循环队列牺牲单元判满示意图【结构说明】环形数组共 8 个槽位（下标 0~7），front 指向当前队头元素槽位，rear 指向下一个待入队的空槽位。队满时 rear 紧挨在 front 逆时针前一格，该空格不存元素以区分 front==rear 的队空状态。"},
    {"chunkId": "117", "courseId": "1", "versionId": "10", "title": "3.2 链队列与双端队列", "kind": "TEXT", "page": 17,
     "content": "链队列采用带头结点的单链表并维护 front 和 rear 两个指针，入队改 rear->next，出队改 front->next，时间复杂度均为 O(1)，注意删除最后一个元素时需将 rear 重新指向头结点。"},
    {"chunkId": "118", "courseId": "1", "versionId": "10", "title": "图 3.3 共享栈双端相向增长示意图", "kind": "FIGURE", "page": 18,
     "content": "【图题】图 3.3 共享栈双端相向增长示意图【结构说明】同一块连续数组下标 0 端为 0 号栈栈底，top0 向右递增；下标 MAXSIZE-1 端为 1 号栈栈底，top1 向左递减；两指针相邻即 top0+1==top1 时数组已满无法继续压栈。"},
]

# 对照课程《操作系统》4 条自编切片（刻意包含同名术语“单链表/队列/栈”，用于跨课硬隔离验证）
OS_CHUNKS = [
    {"chunkId": "201", "courseId": "2", "versionId": "20", "title": "OS 1.1 进程控制块单链表就绪队列", "kind": "TEXT", "page": 1,
     "content": "操作系统内核使用单链表串联进程控制块 PCB 构成就绪队列，时间片轮转调度每次从队头取进程运行，时间片耗尽放回队尾。"},
    {"chunkId": "202", "courseId": "2", "versionId": "20", "title": "OS 1.2 内核栈与用户栈切换", "kind": "TEXT", "page": 2,
     "content": "进程陷入系统调用时 CPU 从用户栈切换到该进程专属的内核栈，保存寄存器现场与返回地址，防止用户态栈指针污染内核。"},
    {"chunkId": "203", "courseId": "2", "versionId": "20", "title": "OS 1.3 多级反馈队列调度", "kind": "TEXT", "page": 3,
     "content": "多级反馈队列维护多个不同优先级的就绪队列，新到达进程进入最高优先级队列，若一个时间片未完成则降级到下一优先级队列。"},
    {"chunkId": "204", "courseId": "2", "versionId": "20", "title": "OS 1.4 顺序表页表与 TLB 快表", "kind": "TEXT", "page": 4,
     "content": "分页内存管理使用数组形式的顺序表保存页表项，逻辑页号直接作为下标索引物理块号，并借助硬件快表 TLB 加速地址变换。"},
]

# 严格对齐 docs/09-系统测试方案.md 第 5.1 节的 24 道主课分层评测题
EVAL_QUESTIONS = [
    # 1. 基本术语与事实（4题）
    {"id": "Q01", "group": "基本术语与事实", "query": "顺序表按位序查找第 i 个元素的时间复杂度是多少？", "expected": ["101"]},
    {"id": "Q02", "group": "基本术语与事实", "query": "单链表引入头结点有什么作用？", "expected": ["105"]},
    {"id": "Q03", "group": "基本术语与事实", "query": "n 个不同元素进栈有多少种合法的出栈序列？", "expected": ["110"]},
    {"id": "Q04", "group": "基本术语与事实", "query": "链队列删除最后一个元素时需要注意什么？", "expected": ["117"]},
    # 2. 口语转述（4题，重点检验语义向量路与重排对 BM25 漏词的补强）
    {"id": "Q05", "group": "口语转述", "query": "数组存的列表每次往中间塞一个数为什么很慢？", "expected": ["102"]},
    {"id": "Q06", "group": "口语转述", "query": "环形排队什么时候再也塞不进新元素了？", "expected": ["115", "116"]},
    {"id": "Q07", "group": "口语转述", "query": "怎样不新开内存就把一条链表彻底倒过来？", "expected": ["106"]},
    {"id": "Q08", "group": "口语转述", "query": "怎么用一根数组同时给两个后进先出容器省空间？", "expected": ["111", "118"]},
    # 3. C 代码与精确标识（4题，重点检验代码标识符保留分词 + 混合检索）
    {"id": "Q09", "group": "C代码与精确标识", "query": "InitList 函数是如何初始化 L.elem 和 L.length 的？", "expected": ["103"]},
    {"id": "Q10", "group": "C代码与精确标识", "query": "双向链表删除结点中 p->prior->next = p->next 这段代码的作用是什么？", "expected": ["109"]},
    {"id": "Q11", "group": "C代码与精确标识", "query": "循环队列中 (Q.rear - Q.front + MAXSIZE) % MAXSIZE 计算的是什么？", "expected": ["115"]},
    {"id": "Q12", "group": "C代码与精确标识", "query": "带尾指针的循环单链表里 rear->next 指向哪里？", "expected": ["108"]},
    # 4. 比较题或复合题（4题，检验双侧子问题拆分与双侧证据同时覆盖）
    {"id": "Q13", "group": "比较题/复合题", "query": "比较顺序表和单链表在按位序查找与插入复杂度上的区别", "expected": ["101", "102", "104", "105"], "sides": [["101", "102"], ["104", "105"]]},
    {"id": "Q14", "group": "比较题/复合题", "query": "顺序栈和链栈在空间溢出与存储结构上有什么区别？", "expected": ["111", "112"], "sides": [["111"], ["112"]]},
    {"id": "Q15", "group": "比较题/复合题", "query": "对比栈和队列在操作端与元素进出原则上的异同", "expected": ["110", "114"], "sides": [["110"], ["114"]]},
    {"id": "Q16", "group": "比较题/复合题", "query": "比较循环队列和链队列在实现方式与判满条件上的差异", "expected": ["115", "117"], "sides": [["115", "116"], ["117"]]},
    # 5. 图示理解（4题）
    {"id": "Q17", "group": "图示理解", "query": "图 2.1 单链表插入指针修改示意图为什么必须先连 s->next 再改 p->next？", "expected": ["107"]},
    {"id": "Q18", "group": "图示理解", "query": "图 3.2 循环队列牺牲单元判满示意图中 rear 和 front 的相对位置是怎样的？", "expected": ["116"]},
    {"id": "Q19", "group": "图示理解", "query": "图 3.3 共享栈双端相向增长示意图中 top0 和 top1 怎么移动以及何时满？", "expected": ["118", "111"]},
    {"id": "Q20", "group": "图示理解", "query": "单链表插入示意图如果先把 p->next 改成 s 会发生什么后果？", "expected": ["107"]},
    # 6. 依据不足/无答案题（4题）
    {"id": "Q21", "group": "依据不足", "query": "TCP 三次握手为什么不能改成两次握手？", "expected": []},
    {"id": "Q22", "group": "依据不足", "query": "红黑树插入后变色与左旋右旋的五条性质分别是什么？", "expected": []},
    {"id": "Q23", "group": "依据不足", "query": "B+ 树相比 B 树为什么更适合做 MySQL InnoDB 索引？", "expected": []},
    {"id": "Q24", "group": "依据不足", "query": "Dijkstra 最短路径算法为什么不能处理负权边？", "expected": []},
]

# 4 组跨课程同名术语隔离对照题
CROSS_COURSE_CASES = [
    {"id": "ISO01", "courseId": "1", "query": "单链表是怎么通过指针连接结点的？", "expectedCourse": "1"},
    {"id": "ISO02", "courseId": "2", "query": "单链表在内核就绪队列里怎么参与时间片轮转调度？", "expectedCourse": "2"},
    {"id": "ISO03", "courseId": "1", "query": "顺序表支持随机存取的原因是什么？", "expectedCourse": "1"},
    {"id": "ISO04", "courseId": "2", "query": "操作系统里页表顺序表和 TLB 快表有什么关系？", "expectedCourse": "2"},
]


def percentile(values: list[int], p: float) -> int:
    """计算整型耗时列表的指定百分位数。"""
    if not values:
        return 0
    s = sorted(values)
    idx = min(len(s) - 1, max(0, math.ceil(len(s) * p) - 1))
    return s[idx]


def make_evidence_dict(chunk: dict) -> dict:
    """将测试切片字典转换为与 RagEvidenceService 一致的复核证据结构。"""
    return {
        "chunkId": chunk["chunkId"],
        "documentId": chunk["courseId"],
        "documentVersionId": chunk["versionId"],
        "documentTitle": "数据结构自编评测集" if chunk["courseId"] == "1" else "操作系统对照评测集",
        "title": chunk["title"],
        "kind": chunk["kind"],
        "content": chunk["content"],
        "pdfPageFrom": chunk["page"],
        "pdfPageTo": chunk["page"],
        "externalTextAllowed": True,
        "externalImageAllowed": False,
    }


async def run_ablation() -> dict:
    """执行 4 配置真实消融实验、4 组跨课隔离验证与 4 组真实 qwen3.8-flash Agent 抽测。"""
    tmp_dir = Path(tempfile.mkdtemp(prefix="cm_eval_chroma_"))
    try:
        client_chroma = chromadb.PersistentClient(path=str(tmp_dir))
        coll = client_chroma.get_or_create_collection("eval_rag_1024", metadata={"hnsw:space": "cosine"})
        all_chunks = DS_CHUNKS + OS_CHUNKS
        chunk_by_id = {c["chunkId"]: c for c in all_chunks}

        # 1. 真实调用百炼 text-embedding-v4 将两门课程共 22 条切片写入同一 Chroma 集合
        ep = embedding_endpoint()
        dims = settings.dashscope_embedding_dimensions
        texts = [f"{c['title']}\n{c['content']}" for c in all_chunks]
        vectors: list[list[float]] = []
        async with httpx.AsyncClient(
            headers={"Authorization": f"Bearer {settings.dashscope_api_key.strip()}"},
            timeout=25.0,
            follow_redirects=False,
        ) as http_client:
            for start in range(0, len(texts), 8):
                batch_vecs = await embed(http_client, ep, texts[start:start + 8], dims)
                vectors.extend(batch_vecs)

        coll.add(
            ids=[f"c{c['courseId']}-k{c['chunkId']}" for c in all_chunks],
            embeddings=vectors,
            documents=texts,
            metadatas=[{"course_id": c["courseId"], "version_id": c["versionId"], "chunk_id": c["chunkId"]} for c in all_chunks],
        )

        # 2. 按课程分别构建隔离的 BM25Okapi 语料
        bm25_by_course: dict[str, tuple[list[dict], BM25Okapi]] = {}
        for cid, subset in (("1", DS_CHUNKS), ("2", OS_CHUNKS)):
            tokenized = [tokenize(f"{c['title']}\n{c['content']}") for c in subset]
            bm25_by_course[cid] = (subset, BM25Okapi(tokenized))

        async def recall_bm25(cid: str, sub_queries: list[str]) -> tuple[list[RecallHit], int]:
            """在单课程隔离语料上执行 BM25 召回。"""
            t0 = time.perf_counter()
            subset, bm25 = bm25_by_course[cid]
            per_sub = BM25_TOP_K if len(sub_queries) == 1 else max(1, BM25_TOP_K // len(sub_queries))
            per_lists = []
            for s_idx, sq in enumerate(sub_queries):
                q_toks = tokenize(sq)
                scores = bm25.get_scores(q_toks) if q_toks else []
                ranked = sorted([(float(scores[i]), i) for i in range(len(subset)) if float(scores[i]) > 0.0],
                                key=lambda p: (-p[0], int(subset[p[1]]["chunkId"])))
                per_lists.append([
                    RecallHit(subset[doc_i]["chunkId"], subset[doc_i]["versionId"], round(sc, 6), r_i, {s_idx})
                    for r_i, (sc, doc_i) in enumerate(ranked[:per_sub], start=1)
                ])
            return _interleave_sub_hits(per_lists, BM25_TOP_K), int(round((time.perf_counter() - t0) * 1000))

        async def recall_vector(cid: str, sub_queries: list[str], http_client: httpx.AsyncClient) -> tuple[list[RecallHit], int]:
            """调用真实 text-embedding-v4 并在 course_id 硬过滤下查询 Chroma。"""
            t0 = time.perf_counter()
            q_vecs = await embed(http_client, ep, sub_queries, dims)
            per_sub = VECTOR_TOP_K if len(sub_queries) == 1 else max(1, VECTOR_TOP_K // len(sub_queries))
            per_lists = []
            for s_idx, qv in enumerate(q_vecs):
                res = coll.query(
                    query_embeddings=[qv],
                    n_results=min(per_sub, len(bm25_by_course[cid][0])),
                    where={"course_id": cid},
                    include=["metadatas", "distances"],
                )
                metas = (res.get("metadatas") or [[]])[0]
                dists = (res.get("distances") or [[]])[0]
                per_lists.append([
                    RecallHit(str(m["chunk_id"]), str(m["version_id"]), round(1.0 - float(d), 6), r_i, {s_idx})
                    for r_i, (m, d) in enumerate(zip(metas, dists), start=1)
                ])
            return _interleave_sub_hits(per_lists, VECTOR_TOP_K), int(round((time.perf_counter() - t0) * 1000))

        # 3. 逐题运行 4 种配置（BM25 / Vector / Hybrid-RRF / Hybrid+qwen3-rerank）
        configs = ("bm25_only", "vector_only", "hybrid_rrf", "hybrid_rerank")
        metrics = {
            cfg: {"hit1": 0, "hit4": 0, "mrr4": 0.0, "compare_both": 0, "by_group": {}, "latencies": []}
            for cfg in configs
        }
        no_answer_scores: list[dict] = []
        per_question_rows: list[dict] = []

        resolved_ds = {c["chunkId"]: make_evidence_dict(c) for c in DS_CHUNKS}

        async with httpx.AsyncClient(
            headers={"Authorization": f"Bearer {settings.dashscope_api_key.strip()}"},
            timeout=25.0,
            follow_redirects=False,
        ) as http_client:
            for item in EVAL_QUESTIONS:
                q = item["query"]
                sub_qs = split_sub_queries(q)
                bm_hits, bm_ms = await recall_bm25("1", sub_qs)
                vec_hits, vec_ms = await recall_vector("1", sub_qs, http_client)

                fused = fuse_candidates(bm_hits, vec_hits, resolved_ds, sub_query_count=len(sub_qs),
                                        limit=RERANK_INPUT_LIMIT, protected_k=PROTECTED_TOP_K)
                t_rr = time.perf_counter()
                rr_out = await _rerank_candidates(q, fused)
                rr_ms = int(round((time.perf_counter() - t_rr) * 1000))

                top_by_cfg = {
                    "bm25_only": [h.chunk_id for h in bm_hits[:EVAL_TOP_K]],
                    "vector_only": [h.chunk_id for h in vec_hits[:EVAL_TOP_K]],
                    "hybrid_rrf": [c.chunk_id for c in select_final_evidence(fused, len(sub_qs), EVAL_TOP_K)],
                    "hybrid_rerank": [c.chunk_id for c in select_final_evidence([x for x, _ in rr_out["ordered"]], len(sub_qs), EVAL_TOP_K)],
                }
                lat_by_cfg = {
                    "bm25_only": bm_ms,
                    "vector_only": vec_ms,
                    "hybrid_rrf": max(bm_ms, vec_ms),
                    "hybrid_rerank": max(bm_ms, vec_ms) + rr_ms,
                }
                top1_rerank_score = rr_out["ordered"][0][1] if rr_out["ordered"] else None

                expected = set(item["expected"])
                if not expected:
                    rejected = (top1_rerank_score is None) or (top1_rerank_score < settings.rag_min_rerank_score)
                    no_answer_scores.append({
                        "id": item["id"], "query": q, "bm25Hits": len(bm_hits),
                        "top1Rerank": top1_rerank_score, "rejectedAsInsufficient": rejected,
                    })
                    continue

                grp = item["group"]
                for cfg in configs:
                    m = metrics[cfg]
                    m["latencies"].append(lat_by_cfg[cfg])
                    g_stat = m["by_group"].setdefault(grp, {"total": 0, "hit4": 0})
                    g_stat["total"] += 1
                    top4 = top_by_cfg[cfg]
                    if top4 and top4[0] in expected:
                        m["hit1"] += 1
                    first_rank = next((i + 1 for i, cid in enumerate(top4) if cid in expected), None)
                    if first_rank is not None:
                        m["hit4"] += 1
                        m["mrr4"] += 1.0 / first_rank
                        g_stat["hit4"] += 1
                    if "sides" in item:
                        both = all(any(cid in side for cid in top4) for side in item["sides"])
                        if both:
                            m["compare_both"] += 1

                per_question_rows.append({
                    "id": item["id"], "group": grp, "subQueries": sub_qs,
                    "expected": item["expected"], "top4": top_by_cfg, "top1Rerank": top1_rerank_score,
                })

            # 4. 4 组跨课程同名术语硬隔离验证
            isolation_results = []
            for iso in CROSS_COURSE_CASES:
                cid = iso["courseId"]
                sub_qs = split_sub_queries(iso["query"])
                bm_hits, _ = await recall_bm25(cid, sub_qs)
                vec_hits, _ = await recall_vector(cid, sub_qs, http_client)
                all_hit_ids = [h.chunk_id for h in bm_hits + vec_hits]
                leaked = [k for k in all_hit_ids if chunk_by_id[k]["courseId"] != iso["expectedCourse"]]
                isolation_results.append({
                    "id": iso["id"], "courseId": cid, "query": iso["query"],
                    "bm25Count": len(bm_hits), "vectorCount": len(vec_hits), "crossCourseLeaks": len(leaked),
                })

        # 5. 抽测 4 组真实百炼 qwen3.8-flash LangGraph Agent 端到端路由与生成
        async def _agent_retrieve(query: str, chapter_id: str | None) -> dict:
            sub_qs = split_sub_queries(query)
            bm_h, _ = await recall_bm25("1", sub_qs)
            async with httpx.AsyncClient(headers={"Authorization": f"Bearer {settings.dashscope_api_key.strip()}"}, timeout=20.0) as hc:
                vec_h, _ = await recall_vector("1", sub_qs, hc)
            fs = fuse_candidates(bm_h, vec_h, resolved_ds, len(sub_qs))
            rr = await _rerank_candidates(query, fs)
            sel = select_final_evidence([x for x, _ in rr["ordered"]], len(sub_qs), EVIDENCE_LIMIT)
            score_map = {x.chunk_id: sc for x, sc in rr["ordered"]}
            return {
                "outcome": "MATCHED",
                "stages": [{"stage": "bm25", "hitCount": len(bm_h)}, {"stage": "rerank", "status": rr["status"]}],
                "evidence": [{**c.evidence, "evidenceNo": f"E{i+1}", "rerankScore": score_map.get(c.chunk_id)} for i, c in enumerate(sel)],
            }

        async def _stats() -> dict:
            return {"courseId": "1", "validAttempts": 4, "correctCount": 2, "wrongCount": 2, "accuracy": 0.5,
                    "knowledgePoints": [{"knowledgePointId": "12", "title": "单链表", "validAttempts": 3, "wrongCount": 2, "sampleStatus": "SUFFICIENT"}]}

        async def _wrongs(limit: int = 10) -> list[dict]:
            return [{"questionId": "9", "knowledgePointId": "12", "knowledgePointTitle": "单链表", "wrongCount": 2, "stemPreview": "单链表插入时间复杂度"}]

        async def _outline(ch=None) -> list[dict]:
            return [{"chapterId": "1", "title": "线性表", "sortOrder": 1, "knowledgePoints": [{"knowledgePointId": "12", "title": "单链表"}]}]

        async def _noop(*a, **k):
            return None

        agent_deps = AgentDeps(
            retrieve=_agent_retrieve, get_stats=_stats, get_wrongs=_wrongs, get_outline=_outline,
            get_message=_noop, get_evidence_image=_noop, chat_complete=_call_dashscope_chat,
            get_plan_summary=lambda: asyncio.sleep(0, result={"courseId": "1", "activePlan": None}),
        )
        agent_cases = [
            ("AG-QA", "CHAT", "图 2.1 单链表插入指针修改为什么必须先连 s->next 再改 p->next？", "course_qa", "ANSWERED"),
            ("AG-NOANS", "CHAT", "TCP 三次握手为什么不能改成两次握手？", "course_qa", "INSUFFICIENT_EVIDENCE"),
            ("AG-PRAC", "CHAT", "请给我出一道循环队列判满条件的单选题", "practice_generation", "ANSWERED"),
            ("AG-MIX", "CHAT", "我最近单链表错得多，顺便讲讲单链表插入的时间复杂度原理", "mixed_help", "ANSWERED"),
        ]
        agent_results = []
        for aid, entry, q, exp_intent, exp_outcome in agent_cases:
            t0 = time.perf_counter()
            res = await run_agent_execution(
                payload={
                    "context": {"executionId": f"eval-{aid}", "entry": entry, "courseId": "1", "actorRole": "STUDENT",
                                "allowedTools": ["retrieval_scope", "retrieval_chunks", "evidence_resolution",
                                                 "course_outline", "learning_statistics", "wrong_question_summaries"],
                                "scopeRevision": "eval-1"},
                    "input": {"text": q},
                    "history": {"summaryText": None, "throughSeqNo": None, "recentMessages": []},
                },
                execution_token="a" * 64,
                request_id=f"req-{aid}",
                deps=agent_deps,
            )
            ms = int(round((time.perf_counter() - t0) * 1000))
            agent_results.append({
                "id": aid, "intent": res["intent"], "expectedIntent": exp_intent,
                "outcome": res["outcome"], "expectedOutcome": exp_outcome,
                "citationCount": len(res["evidenceRefs"]),
                "practiceCount": len(res["practiceQuestions"]),
                "elapsedMs": ms,
                "answerPreview": (res["answer"] or "")[:80].replace("\n", " "),
            })

        # 汇总报表
        summary = {}
        for cfg in configs:
            m = metrics[cfg]
            lats = m["latencies"]
            summary[cfg] = {
                "hit1": f"{m['hit1']}/20 ({m['hit1']/20*100:.1f}%)",
                "hit4": f"{m['hit4']}/20 ({m['hit4']/20*100:.1f}%)",
                "mrr4": round(m["mrr4"] / 20.0, 4),
                "compareBothSides": f"{m['compare_both']}/4",
                "byGroup": m["by_group"],
                "latencyMeanMs": int(round(statistics.mean(lats))) if lats else 0,
                "latencyP50Ms": percentile(lats, 0.50),
                "latencyP95Ms": percentile(lats, 0.95),
            }

        return {
            "corpusStats": {
                "dsChunks": len(DS_CHUNKS),
                "osChunks": len(OS_CHUNKS),
                "embeddingModel": "text-embedding-v4",
                "dimensions": dims,
                "rerankModel": settings.dashscope_rerank_model,
                "chatModel": settings.dashscope_chat_model,
                "evalTopK": EVAL_TOP_K,
                "productionEvidenceLimit": EVIDENCE_LIMIT,
            },
            "ablationSummary": summary,
            "noAnswerGuard": {
                "rejectedCount": sum(1 for r in no_answer_scores if r["rejectedAsInsufficient"]),
                "total": len(no_answer_scores),
                "details": no_answer_scores,
            },
            "crossCourseIsolation": {
                "totalCases": len(isolation_results),
                "totalLeaks": sum(r["crossCourseLeaks"] for r in isolation_results),
                "details": isolation_results,
            },
            "agentLiveCases": agent_results,
            "perQuestion": per_question_rows,
        }
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


if __name__ == "__main__":
    report = asyncio.run(run_ablation())
    out_path = ROOT / "data" / "local" / "rag_ablation_report.json"
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({
        "ablationSummary": report["ablationSummary"],
        "noAnswerGuard": report["noAnswerGuard"],
        "crossCourseIsolation": report["crossCourseIsolation"],
        "agentLiveCases": report["agentLiveCases"],
    }, ensure_ascii=False, indent=2))
