"""验证 RAG 索引文本组装（含切片标题）与中文/代码标识 BM25 分词行为。"""

from app.rag_index import IndexChunk, index_text, tokenize


def test_index_text_prepends_non_duplicate_title() -> None:
    """验证标题非空且未重复出现在正文开头时会拼接到索引文本前部。"""
    chunk = IndexChunk(
        chunkId="1",
        chapterId="10",
        knowledgePointId="100",
        title="2.3 单链表的插入",
        content="执行 s->next = p->next; p->next = s; 完成节点插入。",
        kind="TEXT",
        pdfPageFrom=35,
        pdfPageTo=35,
        printedPageLabel="29",
    )
    combined = index_text(chunk)
    assert combined.startswith("2.3 单链表的插入\n")
    assert "s->next = p->next" in combined


def test_index_text_avoids_duplicate_leading_title() -> None:
    """验证正文已经以标题开头时不重复拼接标题。"""
    chunk = IndexChunk(
        chunkId="2",
        chapterId="10",
        knowledgePointId="100",
        title="循环队列判满",
        content="循环队列判满条件为 (rear + 1) % max_size == front。",
        kind="TEXT",
        pdfPageFrom=62,
        pdfPageTo=62,
        printedPageLabel=None,
    )
    assert index_text(chunk) == chunk.content


def test_tokenize_preserves_code_identifiers_and_pointers() -> None:
    """验证分词保留中文术语、指针表达式和含下划线的完整代码标识符。"""
    terms = tokenize("2.3 单链表插入：调用 Init_List 并更新 head->next 与 L.elem。")
    assert "head->next" in terms
    assert "l.elem" in terms
    assert "init_list" in terms
    assert any("链表" in term or "单链表" in term for term in terms)
