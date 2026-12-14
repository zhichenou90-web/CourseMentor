package com.example.backend.module.chat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从已核验的知识切片正文中确定性地抽取与当前 AI 回答最相关的一条真实原句，
 * 在不引入额外大模型调用或改写幻觉的前提下，让引用卡片展示具体依据原句。
 */
public final class CitationQuoteExtractor {
    private static final int MAX_QUOTE_CHARS = 120;
    private static final int MIN_CANDIDATE_CHARS = 6;

    private static final Pattern MD_LINK_PATTERN = Pattern.compile("!\\[([^\\]]*)\\]\\([^)]+\\)|\\[([^\\]]+)\\]\\([^)]+\\)");
    private static final Pattern MD_HEADING_PATTERN = Pattern.compile("^#{1,6}\\s+(.+)$");
    private static final Pattern MD_LIST_PREFIX_PATTERN = Pattern.compile("^(?:[-*+]|\\d+[.)])\\s+");
    private static final Pattern TABLE_SEP_PATTERN = Pattern.compile("^\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{2,}:?\\s*\\|?$");
    private static final Pattern ASCII_IDENT_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{1,}");
    private static final Pattern CJK_RUN_PATTERN = Pattern.compile("[\\u4e00-\\u9fff]{2,}");

    /** 私有构造器，防止工具类被实例化。 */
    private CitationQuoteExtractor() {}

    /**
     * 结合 AI 回答中对应编号 {@code [E{citationOrder}]} 的上下文，从知识切片正文中抽取最匹配的真实原句。
     *
     * @param chunkContent  知识切片原始正文
     * @param chunkKind     切片类型（TEXT / FIGURE）
     * @param replyContent  当前 AI 回复正文（可空）
     * @param citationOrder 引用顺序（从 1 开始，对应 [E1]、[E2]...）
     * @return 清理格式并控制在合理长度内的原句摘录；若无可用文本则返回 {@code null}
     */
    public static String extractQuote(String chunkContent, String chunkKind, String replyContent, int citationOrder) {
        if (chunkContent == null || chunkContent.isBlank()) {
            return null;
        }
        List<Candidate> candidates = parseCandidates(chunkContent);
        if (candidates.isEmpty()) {
            return null;
        }

        String context = extractContextAroundCitation(replyContent, citationOrder);
        TokenBag contextTokens = tokenize(context);
        boolean contextMentionsCode = contextTokens.identifiers.size() >= 2;

        Candidate best = null;
        double bestScore = -1.0;
        for (Candidate cand : candidates) {
            TokenBag candTokens = tokenize(cand.text());
            double rawScore = 0.0;
            for (String ident : contextTokens.identifiers) {
                if (candTokens.identifiers.contains(ident)) {
                    rawScore += 3.0;
                }
            }
            for (String gram : contextTokens.cjkBigrams) {
                if (candTokens.cjkBigrams.contains(gram)) {
                    rawScore += 1.0;
                }
            }
            double typeFactor = switch (cand.kind()) {
                case HEADING -> 0.25;
                case CODE -> contextMentionsCode ? 0.9 : 0.72;
                case PROSE -> 1.0;
            };
            double weighted = rawScore * typeFactor;
            if (rawScore > 0.0) {
                int len = cand.text().length();
                if (len >= 16 && len <= 115) {
                    weighted += 0.6;
                } else if (len < 12) {
                    weighted -= 0.4;
                }
            }
            if (weighted > bestScore) {
                bestScore = weighted;
                best = cand;
            }
        }

        // 若提问或回答属于高度概括（与具体词面无重叠），回退取第一条完整非标题正文句
        if (best == null || bestScore <= 0.0) {
            best = pickFallbackCandidate(candidates, chunkKind);
        }
        if (best == null || best.text().isBlank()) {
            return null;
        }
        return truncateNatural(best.text(), MAX_QUOTE_CHARS);
    }

    /** 从 AI 回复文本中提取 [E{order}] 标记前后的局部上下文；未找到标记时退回整段回复摘要。 */
    static String extractContextAroundCitation(String replyContent, int citationOrder) {
        if (replyContent == null || replyContent.isBlank()) {
            return "";
        }
        String text = replyContent.strip();
        if (citationOrder > 0) {
            Pattern citePattern = Pattern.compile("\\[[^\\]]*\\bE" + citationOrder + "\\b[^\\]]*\\]");
            Matcher matcher = citePattern.matcher(text);
            StringBuilder focused = new StringBuilder();
            while (matcher.find()) {
                int start = findClauseStart(text, matcher.start());
                int end = findClauseEnd(text, matcher.end());
                if (!focused.isEmpty()) {
                    focused.append(' ');
                }
                focused.append(text, start, end);
                if (focused.length() >= 480) {
                    break;
                }
            }
            if (!focused.isEmpty()) {
                return focused.toString();
            }
        }
        return text.length() <= 600 ? text : text.substring(0, 600);
    }

    /** 向前寻找当前引用标注所在句子的合理起始位置（最多回溯 160 字）。 */
    private static int findClauseStart(String text, int anchorIdx) {
        int floor = Math.max(0, anchorIdx - 160);
        for (int i = anchorIdx - 1; i >= floor; i--) {
            char ch = text.charAt(i);
            if (ch == '\n' || ch == '。' || ch == '！' || ch == '？') {
                return i + 1;
            }
        }
        return floor;
    }

    /** 向后寻找当前引用标注所在句子的合理结束位置（最多前瞻 80 字）。 */
    private static int findClauseEnd(String text, int anchorEnd) {
        int ceil = Math.min(text.length(), anchorEnd + 80);
        for (int i = anchorEnd; i < ceil; i++) {
            char ch = text.charAt(i);
            if (ch == '\n' || ch == '。' || ch == '！' || ch == '？') {
                return i + 1;
            }
        }
        return ceil;
    }

    /** 将知识切片原文按 Markdown 结构切分为候选语句单元（保护代码块、表格数据行与列表条目）。 */
    static List<Candidate> parseCandidates(String rawContent) {
        String normalized = rawContent.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        List<Candidate> out = new ArrayList<>();
        StringBuilder proseBuf = new StringBuilder();
        boolean inCodeFence = false;
        String fencePrefix = "";
        StringBuilder codeBuf = new StringBuilder();

        for (int idx = 0; idx < lines.length; idx++) {
            String rawLine = lines[idx];
            String trimmed = rawLine.trim();

            if (inCodeFence) {
                if (trimmed.startsWith(fencePrefix)) {
                    flushCodeBuffer(codeBuf, out);
                    inCodeFence = false;
                    fencePrefix = "";
                } else {
                    String codeLine = trimmed;
                    if (!codeLine.isEmpty() && !codeLine.startsWith("# ")) {
                        if (!codeBuf.isEmpty()) {
                            codeBuf.append(' ');
                        }
                        codeBuf.append(codeLine);
                    }
                }
                continue;
            }

            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                flushProseBuffer(proseBuf, out);
                inCodeFence = true;
                fencePrefix = trimmed.startsWith("```") ? "```" : "~~~";
                codeBuf.setLength(0);
                continue;
            }

            if (trimmed.isEmpty()) {
                flushProseBuffer(proseBuf, out);
                continue;
            }

            // Markdown 表格处理：跳过分隔线与紧邻分隔线上方的表头行，保留可读的数据行
            if (trimmed.startsWith("|")) {
                flushProseBuffer(proseBuf, out);
                if (TABLE_SEP_PATTERN.matcher(trimmed).matches()) {
                    continue;
                }
                boolean isTableHeader = idx + 1 < lines.length
                        && TABLE_SEP_PATTERN.matcher(lines[idx + 1].trim()).matches();
                if (isTableHeader) {
                    continue;
                }
                String rowSentence = formatTableRow(trimmed);
                if (isUsableCandidate(rowSentence)) {
                    out.add(new Candidate(rowSentence, CandidateKind.PROSE));
                }
                continue;
            }

            // Markdown 标题行记录为降权候选，优先展示正文解释句
            Matcher headingMatcher = MD_HEADING_PATTERN.matcher(trimmed);
            if (headingMatcher.matches()) {
                flushProseBuffer(proseBuf, out);
                String heading = cleanInlineMarkdown(headingMatcher.group(1));
                if (isUsableCandidate(heading)) {
                    out.add(new Candidate(heading, CandidateKind.HEADING));
                }
                continue;
            }

            // 引用块或列表条目独立成条，避免不同要点混成一句
            if (trimmed.startsWith(">")) {
                flushProseBuffer(proseBuf, out);
                String quoteLine = cleanInlineMarkdown(trimmed.replaceFirst("^>+\\s*", ""));
                addSplitSentences(quoteLine, CandidateKind.PROSE, out);
                continue;
            }

            Matcher listMatcher = MD_LIST_PREFIX_PATTERN.matcher(trimmed);
            if (listMatcher.find()) {
                flushProseBuffer(proseBuf, out);
                String itemLine = cleanInlineMarkdown(trimmed.substring(listMatcher.end()));
                addSplitSentences(itemLine, CandidateKind.PROSE, out);
                continue;
            }

            if (!proseBuf.isEmpty()) {
                proseBuf.append(' ');
            }
            proseBuf.append(trimmed);
        }

        if (inCodeFence) {
            flushCodeBuffer(codeBuf, out);
        }
        flushProseBuffer(proseBuf, out);
        return out;
    }

    /** 清空累积段落缓冲，清理行内标记后按句末标点切分加入候选集。 */
    private static void flushProseBuffer(StringBuilder proseBuf, List<Candidate> out) {
        if (proseBuf.isEmpty()) {
            return;
        }
        String cleaned = cleanInlineMarkdown(proseBuf.toString());
        proseBuf.setLength(0);
        addSplitSentences(cleaned, CandidateKind.PROSE, out);
    }

    /** 将围栏代码块中的紧凑内容收束为单条代码候选。 */
    private static void flushCodeBuffer(StringBuilder codeBuf, List<Candidate> out) {
        if (codeBuf.isEmpty()) {
            return;
        }
        String compact = codeBuf.toString().replaceAll("\\s+", " ").trim();
        codeBuf.setLength(0);
        if (isUsableCandidate(compact)) {
            out.add(new Candidate(compact, CandidateKind.CODE));
        }
    }

    /** 将 Markdown 表格数据行清洗为用“ · ”连接的自然可读短句。 */
    private static String formatTableRow(String rawRow) {
        String stripped = rawRow.replaceAll("^\\|", "").replaceAll("\\|$", "");
        String[] cells = stripped.split("\\|");
        List<String> cleanCells = new ArrayList<>();
        for (String cell : cells) {
            String item = cleanInlineMarkdown(cell);
            if (!item.isEmpty() && !"---".equals(item)) {
                cleanCells.add(item);
            }
        }
        return String.join(" · ", cleanCells);
    }

    /** 按中英文句末标点切分段落，同时保护反引号片段、版本号/小数（如 5.3）及成员调用（如 f.read()）不被截断。 */
    private static void addSplitSentences(String text, CandidateKind kind, List<Candidate> out) {
        if (text == null || text.isBlank()) {
            return;
        }
        int start = 0;
        boolean inBacktick = false;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '`') {
                inBacktick = !inBacktick;
                continue;
            }
            if (inBacktick) {
                continue;
            }
            boolean splitHere = false;
            if (ch == '。' || ch == '！' || ch == '？' || ch == '；') {
                splitHere = true;
            } else if (ch == '.' || ch == '!' || ch == '?') {
                char prev = i > 0 ? text.charAt(i - 1) : '\0';
                char next = i + 1 < len ? text.charAt(i + 1) : '\0';
                boolean numericOrMemberDot = ch == '.' && (Character.isDigit(prev) || Character.isLetterOrDigit(next) || next == '(');
                boolean boundaryAfter = next == '\0' || Character.isWhitespace(next) || isCjk(next);
                splitHere = !numericOrMemberDot && boundaryAfter;
            }
            if (splitHere) {
                String sentence = cleanInlineMarkdown(text.substring(start, i + 1));
                if (isUsableCandidate(sentence)) {
                    out.add(new Candidate(sentence, kind));
                }
                start = i + 1;
            }
        }
        if (start < len) {
            String tail = cleanInlineMarkdown(text.substring(start));
            if (isUsableCandidate(tail)) {
                out.add(new Candidate(tail, kind));
            }
        }
    }

    /** 清理常见行内 Markdown 语法并折叠空白字符，保持文本整洁并与前端 DOM textContent 对齐。 */
    private static String cleanInlineMarkdown(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw;
        Matcher linkMatcher = MD_LINK_PATTERN.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (linkMatcher.find()) {
            String label = linkMatcher.group(1) != null ? linkMatcher.group(1) : linkMatcher.group(2);
            linkMatcher.appendReplacement(sb, Matcher.quoteReplacement(label == null ? "" : label));
        }
        linkMatcher.appendTail(sb);
        text = sb.toString();
        text = text.replace("**", "").replace("__", "").replace("~~", "").replace("`", "");
        return text.replaceAll("\\s+", " ").trim();
    }

    /** 判断候选语句是否包含足够有效内容。 */
    private static boolean isUsableCandidate(String text) {
        if (text == null || text.length() < MIN_CANDIDATE_CHARS) {
            return false;
        }
        int meaningful = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isLetterOrDigit(ch) || isCjk(ch)) {
                meaningful++;
            }
        }
        return meaningful >= 5;
    }

    /** 无关键词命中时的保守兜底策略：优先选正文长句，其次代码，最后标题。 */
    private static Candidate pickFallbackCandidate(List<Candidate> candidates, String chunkKind) {
        if ("FIGURE".equalsIgnoreCase(chunkKind)) {
            return candidates.get(0);
        }
        for (Candidate cand : candidates) {
            if (cand.kind() == CandidateKind.PROSE && cand.text().length() >= 14) {
                return cand;
            }
        }
        for (Candidate cand : candidates) {
            if (cand.kind() == CandidateKind.PROSE) {
                return cand;
            }
        }
        for (Candidate cand : candidates) {
            if (cand.kind() == CandidateKind.CODE) {
                return cand;
            }
        }
        return candidates.get(0);
    }

    /** 当单句过长时在自然停顿处截断，保证引用卡片观感紧凑清晰。 */
    private static String truncateNatural(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int minBreak = Math.max(40, maxChars - 36);
        int bestCut = maxChars - 1;
        for (int i = maxChars - 1; i >= minBreak; i--) {
            char ch = text.charAt(i);
            if (ch == '，' || ch == ',' || ch == '；' || ch == ';' || ch == '：' || ch == ' ' || ch == '·') {
                bestCut = i;
                break;
            }
        }
        return text.substring(0, bestCut).strip() + "…";
    }

    /** 将文本提取为英文/代码标识符集合与中文连续双字切片集合，用于跨语种轻量打分。 */
    private static TokenBag tokenize(String text) {
        Set<String> identifiers = new LinkedHashSet<>();
        Set<String> cjkBigrams = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return new TokenBag(identifiers, cjkBigrams);
        }
        Matcher asciiMatcher = ASCII_IDENT_PATTERN.matcher(text);
        while (asciiMatcher.find()) {
            String token = asciiMatcher.group().toLowerCase(Locale.ROOT);
            if (!isStopIdentifier(token)) {
                identifiers.add(token);
            }
            if (token.contains(".") || token.contains("_")) {
                for (String part : token.split("[._]+")) {
                    if (part.length() >= 2 && !isStopIdentifier(part)) {
                        identifiers.add(part);
                    }
                }
            }
        }
        Matcher cjkMatcher = CJK_RUN_PATTERN.matcher(text);
        while (cjkMatcher.find()) {
            String run = cjkMatcher.group();
            for (int i = 0; i <= run.length() - 2; i++) {
                cjkBigrams.add(run.substring(i, i + 2));
            }
        }
        return new TokenBag(identifiers, cjkBigrams);
    }

    /** 过滤引用标记与过泛英文虚词。 */
    private static boolean isStopIdentifier(String token) {
        return token.length() < 2
                || token.matches("^e\\d+$")
                || Set.of("the", "and", "for", "with", "that", "this", "from", "into", "is", "are", "in", "on", "to", "of", "or", "as").contains(token);
    }

    /** 判断字符是否属于常用汉字区块。 */
    private static boolean isCjk(char ch) {
        return ch >= '\u4e00' && ch <= '\u9fff';
    }

    /** 候选片段语义类别。 */
    enum CandidateKind {
        PROSE, CODE, HEADING
    }

    /** 表示单条清洗后的切片候选句及其类别。 */
    record Candidate(String text, CandidateKind kind) {}

    /** 存储用于相似度打分的英文标识符与中文双字特征集合。 */
    private record TokenBag(Set<String> identifiers, Set<String> cjkBigrams) {}
}
