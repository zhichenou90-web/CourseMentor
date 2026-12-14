package com.example.backend;

import com.example.backend.module.chat.CitationQuoteExtractor;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 CitationQuoteExtractor 从真实知识切片抽取句级原句摘录的准确性与结构兼容性。
 */
class CitationQuoteExtractorTests {

    /** 同一切片包含多句说明时，应结合 [E1] 所在句的语义上下文精确选中对应原句。 */
    @Test
    void extractsMostRelevantSentenceUsingCitationContext() {
        String chunk = """
                如果手动调用 `f = open(...)` 后忘记写 `f.close()`，不仅会造成文件描述符泄漏，还可能导致写缓冲区里的末尾数据未能落盘。
                使用 `with open(...) as f:` 上下文管理器会在离开缩进块时自动关闭文件，即使中途抛出异常也能安全释放资源。
                在 Windows 平台上不传 `encoding` 时会采用系统默认编码，因此文本模式建议显式传入 `encoding="utf-8"`。
                """;
        String reply = "文件写入后推荐用上下文管理器，离开作用域会自动关闭文件 [E1]。"
                + "此外文本打开最好指定 UTF-8 编码 [E2]。";

        String q1 = CitationQuoteExtractor.extractQuote(chunk, "TEXT", reply, 1);
        String q2 = CitationQuoteExtractor.extractQuote(chunk, "TEXT", reply, 2);

        assertThat(q1).contains("with open(...) as f:").contains("自动关闭文件");
        assertThat(q2).contains("encoding=\"utf-8\"");
    }

    /** 应兼容 [E1、E2] 组合引用标注，并跳过 Markdown 表格表头与分隔线提取对应数据行。 */
    @Test
    void extractsMarkdownTableRowAndHandlesCombinedCitationBadge() {
        String chunk = """
                | 模式字符 | 含义说明 | 关键行为 |
                | --- | --- | --- |
                | `r` | 只读（默认） | 文件指针在开头；文件不存在时抛出 `FileNotFoundError` |
                | `w` | 写入（覆盖） | 若文件存在先清空原内容；不存在则自动新建文件 |
                """;
        String reply = "只读模式下如果文件不存在会直接报错抛出 FileNotFoundError [E1、E2]。";

        String quote = CitationQuoteExtractor.extractQuote(chunk, "TEXT", reply, 2);
        assertThat(quote).contains("r · 只读（默认）").contains("FileNotFoundError");
    }

    /** 章节编号 5.3 与方法调用 f.read() 中的英文句点不应把完整句子错误切碎。 */
    @Test
    void protectsNumericDotsAndMethodCallsFromSentenceSplitting() {
        String chunk = "Python 第 5.3 节介绍了作用域链查找规则，调用 f.read() 一次会读取全部剩余内容并按需返回字符串。";
        String reply = "具体规则见 [E1]。";

        String quote = CitationQuoteExtractor.extractQuote(chunk, "TEXT", reply, 1);
        assertThat(quote).isEqualTo("Python 第 5.3 节介绍了作用域链查找规则，调用 f.read() 一次会读取全部剩余内容并按需返回字符串。");
    }

    /** 回答偏概括且无词汇直接重叠时，应跳过短标题并回退选取第一条完整正文说明句，超长时自然截断。 */
    @Test
    void fallsBackToFirstProseSentenceAndTruncatesNaturally() {
        String chunk = """
                ## 小节标题
                这是一段用于说明文件持久化机制的核心工程原则：无论程序运行期间在内存中构造了多少临时数据结构或缓存对象，只要操作系统回收进程，未落盘的全部状态都会彻底丢失，因此关键配置信息、学习进度记录与高频错题摘要必须先完成序列化校验，再可靠写入本地磁盘文件或持久化数据库事务中保存。
                """;
        String quote = CitationQuoteExtractor.extractQuote(chunk, "TEXT", "这里没有重叠词汇 [E1]。", 1);

        assertThat(quote).isNotNull();
        assertThat(quote).startsWith("这是一段用于说明文件持久化机制的核心工程原则");
        assertThat(quote.length()).isLessThanOrEqualTo(121);
        assertThat(quote).endsWith("…");
    }
}
