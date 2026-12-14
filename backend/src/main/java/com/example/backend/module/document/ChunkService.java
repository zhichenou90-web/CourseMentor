package com.example.backend.module.document;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 管理同一资料版本的候选切片及审核状态。 */
@Service
class ChunkService {
    private static final ObjectMapper FLAGS_JSON = new ObjectMapper();
    private static final String SELECT = """
            SELECT k.*, v.document_id FROM knowledge_chunk k
            JOIN document_version v ON v.id=k.document_version_id AND v.course_id=k.course_id
            """;
    /** 两个列表共用质检谓词，快捷筛选只统计启用项，原等级仍可查停用历史。 */
    private static String qualityFilter(String quality) {
        return switch (quality == null ? "" : quality) {
            case "FIGURE" -> "k.is_enabled=1 AND " + DocumentRepository.FIGURE_CONDITION;
            case "REVIEW" -> "k.is_enabled=1 AND " + DocumentRepository.REVIEW_CONDITION;
            case "BLOCKING" -> "k.is_enabled=1 AND k.quality_status='ERROR'";
            case "PASS" -> "k.quality_status='PASS'";
            case "WARNING" -> "k.quality_status='WARNING'";
            case "ERROR" -> "k.quality_status='ERROR'";
            default -> "1=1";
        };
    }

    private final DocumentRepository repo;
    private final DocumentFiles files;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    /** 注入切片持久化、文件访问和事务依赖。 */
    ChunkService(DocumentRepository repo, DocumentFiles files, TransactionTemplate transactions, ObjectMapper json) {
        this.repo = repo;
        this.files = files;
        this.transactions = transactions;
        this.json = json;
    }

    /** 按课程跨资料分页读取切片，支持按章节、知识点、资料、版本、状态、质检等级、仅当前发布版本和关键字组合筛选。 */
    DocumentData.Page<ChunkData.View> listByCourse(long course, Long chapterId, Long knowledgePointId, Long documentId,
                                                   Long versionId, String state, String qualityStatus, String keyword,
                                                   boolean publishedOnly, int page, int size) {
        repo.requireCourse(course, false);
        int onlyPublished = publishedOnly ? 1 : 0;
        String filter = """
                WHERE k.course_id=?
                AND (? = 0 OR (d.availability_status='ACTIVE' AND d.current_version_id=k.document_version_id
                  AND k.is_enabled=1 AND k.review_status='APPROVED'))
                AND (? IS NULL OR k.chapter_id=?)
                AND (? IS NULL OR k.knowledge_point_id=?)
                AND (? IS NULL OR v.document_id=?)
                AND (? IS NULL OR k.document_version_id=?)
                AND (? IS NULL OR (?='DISABLED' AND k.is_enabled=0)
                  OR (k.is_enabled=1 AND k.review_status=?))
                AND (%s)
                AND (? IS NULL OR LOCATE(?, CONCAT_WS(' ', k.title, k.content))>0)
                """.formatted(qualityFilter(qualityStatus));
        Object[] args = {
                course, onlyPublished, chapterId, chapterId, knowledgePointId, knowledgePointId,
                documentId, documentId, versionId, versionId,
                state, state, state, keyword, keyword
        };
        long count = repo.db.queryForObject("""
                SELECT COUNT(*) FROM knowledge_chunk k
                JOIN document_version v ON v.id=k.document_version_id AND v.course_id=k.course_id
                JOIN course_document d ON d.id=v.document_id AND d.course_id=v.course_id
                """ + filter, Long.class, args);
        var queryArgs = new ArrayList<Object>(java.util.Arrays.asList(args));
        queryArgs.add(size);
        queryArgs.add((page - 1L) * size);
        var items = repo.db.query("""
                SELECT k.*, v.document_id FROM knowledge_chunk k
                JOIN document_version v ON v.id=k.document_version_id AND v.course_id=k.course_id
                JOIN course_document d ON d.id=v.document_id AND d.course_id=v.course_id
                """ + filter + " ORDER BY k.document_version_id DESC, k.pdf_page_from, k.chunk_no LIMIT ? OFFSET ?",
                ChunkService::row, queryArgs.toArray());
        return new DocumentData.Page<>(items, page, size, count);
    }

    /** 按课程及版本分页读取切片，支持审核状态、质检等级和正文关键字筛选。 */
    DocumentData.Page<ChunkData.View> list(long course, long document, long version, String state,
                                           String qualityStatus, String keyword, int page, int size) {
        repo.version(course, document, version);
        String filter = """
                WHERE k.course_id=? AND k.document_version_id=?
                AND (? IS NULL OR (?='DISABLED' AND k.is_enabled=0)
                  OR (k.is_enabled=1 AND k.review_status=?))
                AND (%s)
                AND (? IS NULL OR LOCATE(?, CONCAT_WS(' ', k.title, k.content))>0)
                """.formatted(qualityFilter(qualityStatus));
        Object[] args = {course, version, state, state, state, keyword, keyword};
        long count = repo.db.queryForObject("SELECT COUNT(*) FROM knowledge_chunk k " + filter, Long.class, args);
        var items = repo.db.query(SELECT + filter + " ORDER BY k.pdf_page_from, k.chunk_no LIMIT ? OFFSET ?",
                ChunkService::row, course, version, state, state, state, keyword, keyword, size, (page - 1L) * size);
        return new DocumentData.Page<>(items, page, size, count);
    }

    /** 读取属于指定课程的单条切片。 */
    ChunkData.View detail(long course, long chunk) {
        var rows = repo.db.query(SELECT + " WHERE k.course_id=? AND k.id=?", ChunkService::row, course, chunk);
        if (rows.isEmpty()) throw DocumentError.missing();
        return rows.get(0);
    }

    /** 基于已生成标准 Markdown 整篇切分，或在无 Markdown 稿时按受限原页范围生成切片候选。 */
    DocumentData.JobView queue(long course, long document, long version, ChunkData.Generate input,
                               String operationKey, ChunkData.Actor actor) throws IOException {
        var source = repo.version(course, document, version);
        boolean hasMarkdown = source.markdownKey() != null && !source.markdownKey().isBlank();
        final int from;
        final int to;
        if (hasMarkdown) {
            int totalPages = source.parsedKey() == null
                    ? Math.max(1, source.ingestPageTo() == null ? 1 : source.ingestPageTo())
                    : files.readPages(source.parsedKey()).size();
            from = input.pdfPageFrom() != null ? input.pdfPageFrom()
                    : (source.ingestPageFrom() != null ? source.ingestPageFrom() : 1);
            to = input.pdfPageTo() != null ? input.pdfPageTo()
                    : (source.ingestPageTo() != null ? source.ingestPageTo() : totalPages);
            if (from < 1 || from > to || to > totalPages) {
                throw invalid("标准 Markdown 切分的起止页码超出有效范围。");
            }
        } else {
            if (input.pdfPageFrom() == null || input.pdfPageTo() == null) {
                throw invalid("当前版本尚未转为标准 Markdown，请填写要切片的起止页码（最多 12 页）。");
            }
            from = input.pdfPageFrom();
            to = input.pdfPageTo();
            checkPages(source, from, to);
            if (to - from + 1 > ChunkData.MAX_BATCH_PAGES) {
                throw invalid("一次最多处理 12 页，请缩小页范围或先转为标准 Markdown。");
            }
        }
        String scope = "chunk-version:" + version;
        String digest = digest(json.writeValueAsString(input));
        return transactions.execute(tx -> {
            repo.requireCourse(course, true);
            var current = editable(course, document, version, true);
            var prior = repo.receipt(actor.id(), scope, "CHUNK_GENERATE", digest(operationKey));
            if (prior != null) {
                if (!digest.equals(prior.digest())) throw conflict("IDEMPOTENCY_CONFLICT", "请求键已用于其他页范围。");
                return json.readValue(prior.response(), DocumentData.JobView.class);
            }
            revision(current.revision(), input.expectedRevision());
            var job = repo.chunkJob(course, version);
            long id;
            boolean scheduled = false;
            if (job == null) {
                id = repo.insert("""
                        INSERT INTO document_job(course_id,document_version_id,job_type,status,
                          expected_revision,pdf_page_from,pdf_page_to,created_at,updated_at)
                        VALUES (?,?,'RECHUNK','QUEUED',?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                        """, course, version, current.revision(), from, to);
                scheduled = true;
            } else {
                id = job.id();
                job = repo.job(id, true);
                if (active(job)) {
                    if (!Objects.equals(job.pageFrom(), from) || !Objects.equals(job.pageTo(), to)) {
                        throw conflict("CHUNK_JOB_ACTIVE", "当前版本正在生成另一批候选，请等任务结束。");
                    }
                } else {
                    repo.db.update("""
                            UPDATE document_job SET status='QUEUED',attempt_no=attempt_no+1,expected_revision=?,
                              pdf_page_from=?,pdf_page_to=?,lease_expires_at=NULL,claimed_at=NULL,finished_at=NULL,
                              error_code=NULL,error_summary=NULL,result_digest=NULL,updated_at=UTC_TIMESTAMP(3)
                            WHERE id=?
                            """, current.revision(), from, to, id);
                    scheduled = true;
                }
            }
            var result = DocumentRepository.view(repo.job(id, true));
            repo.recordReceipt(actor.id(), scope, "CHUNK_GENERATE", digest(operationKey), digest, result.jobId(),
                    json.writeValueAsString(result));
            if (scheduled) repo.audit(actor.id(), course, "CHUNK_GENERATE", "DOCUMENT_JOB", id, actor.trace());
            return result;
        });
    }

    /** 校验后台返回的所有候选都属于任务授权的页范围及约定的切片类型与质检枚举。 */
    void verifyGenerated(DocumentRepository.Job job, List<ChunkData.Generated> values) {
        var seen = new HashSet<String>();
        boolean fromMarkdown = job.markdownKey() != null && !job.markdownKey().isBlank();
        int maxChunks = fromMarkdown ? ChunkData.MAX_CHUNKS_FROM_MARKDOWN : ChunkData.MAX_CHUNKS_PER_BATCH;
        if (job.pageFrom() == null || job.pageTo() == null || values.isEmpty() || values.size() > maxChunks) {
            throw invalid("候选切片的数量或任务页范围无效。");
        }
        for (var item : values) {
            String kind = item == null || item.kind() == null ? "TEXT" : item.kind();
            String quality = item == null || item.qualityStatus() == null ? "PASS" : item.qualityStatus();
            int pageTo = item == null || item.pdfPageTo() == null ? (item == null ? 0 : item.pdfPage()) : item.pdfPageTo();
            if (item == null || item.pdfPage() < job.pageFrom() || pageTo < item.pdfPage() || pageTo > job.pageTo()
                    || item.ordinal() < 1 || item.ordinal() > maxChunks
                    || item.title() == null || item.title().isBlank() || item.title().length() > 180
                    || item.printedPageLabel() != null && item.printedPageLabel().length() > 32
                    || item.content() == null || item.content().isBlank() || item.content().length() > 4000
                    || !Set.of("TEXT", "FIGURE", "TABLE").contains(kind)
                    || !Set.of("PASS", "WARNING", "ERROR").contains(quality)
                    || (item.assetKey() != null && item.assetKey().length() > 64)
                    || !seen.add(origin(item))) {
                throw invalid("候选切片正文、页码或来源序号不符合约定。");
            }
        }
    }

    /** 保存随任务回调落盘的图片资产，并返回同版本全部 assetKey 到主键标识的映射。 */
    record PersistedAsset(String assetKey, String assetType, int pdfPage, String bboxJson,
                          String fileKey, String captionText, String extractSource) {}

    /** 持久化本批新增图片资产，并合并同版本已有的资产映射供后续图文合一切片绑定。 */
    Map<String, Long> persistAssets(DocumentRepository.Job job, List<PersistedAsset> assets) {
        var assetIds = new LinkedHashMap<String, Long>();
        repo.db.query("SELECT asset_key, id FROM document_asset WHERE course_id=? AND document_version_id=?",
                rs -> { assetIds.put(rs.getString("asset_key"), rs.getLong("id")); },
                job.courseId(), job.versionId());
        if (assets != null && !assets.isEmpty()) {
            for (var asset : assets) {
                if (assetIds.containsKey(asset.assetKey())) continue;
                long createdId = repo.insert("""
                        INSERT INTO document_asset(course_id, document_version_id, asset_key, asset_type,
                          pdf_page, bbox_json, file_key, caption_text, extract_source, created_at)
                        VALUES (?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?, ?, UTC_TIMESTAMP(3))
                        """, job.courseId(), job.versionId(), asset.assetKey(), asset.assetType(),
                        asset.pdfPage(), asset.bboxJson(), asset.fileKey(), asset.captionText(), asset.extractSource());
                assetIds.put(asset.assetKey(), createdId);
            }
        }
        return assetIds;
    }

    /** 追加或重算本批候选并关联图片资产、自动质检标记与受校验的目录推荐归属。 */
    void appendGenerated(DocumentRepository.Job job, List<ChunkData.Generated> values, List<PersistedAsset> assets) {
        var version = repo.version(job.courseId(), job.documentId(), job.versionId());
        var assetIds = persistAssets(job, assets);
        boolean replaceMarkdownChunks = job.markdownKey() != null && !job.markdownKey().isBlank();
        if (replaceMarkdownChunks) {
            // 基于标准 Markdown 整篇重切时先清理旧自动切片，防止编辑或删减后残留脏切片
            repo.db.update("DELETE FROM knowledge_chunk WHERE course_id=? AND document_version_id=? AND origin_key IS NOT NULL",
                    job.courseId(), job.versionId());
        }
        var existing = new HashSet<>(repo.db.queryForList("""
                SELECT origin_key FROM knowledge_chunk WHERE course_id=? AND document_version_id=?
                  AND origin_key IS NOT NULL
                """, String.class, job.courseId(), job.versionId()));
        var activeOutline = loadActiveOutline(job.courseId());
        var fallbackChapter = defaultChapter(version);
        int first = nextNumber(job.courseId(), job.versionId());
        int number = first;
        for (var item : values) {
            if (!existing.add(origin(item))) continue;
            String kind = item.kind() == null ? "TEXT" : item.kind();
            String quality = item.qualityStatus() == null ? "PASS" : item.qualityStatus();
            var flags = new ArrayList<String>(item.qualityFlags() == null ? List.of() : item.qualityFlags());
            Long assetId = item.assetKey() == null ? null : assetIds.get(item.assetKey());
            Long chapter = fallbackChapter;
            Long point = null;
            boolean autoClassified = false;
            if (isValidAssignment(activeOutline, item.recommendedChapterId(), item.recommendedKnowledgePointId())) {
                chapter = item.recommendedChapterId();
                point = item.recommendedKnowledgePointId();
                autoClassified = chapter != null;
            }
            if (point == null && !"ERROR".equals(quality) && !flags.contains("UNMATCHED_KP")) {
                // 仅在显式带质检系统时保留原状态，兼容旧测试回调默认 PASS
                if (item.qualityStatus() != null) {
                    flags.add("UNMATCHED_KP");
                    quality = "WARNING";
                }
            }
            String flagsJson = flags.isEmpty() ? null : json.writeValueAsString(flags);
            int pageTo = item.pdfPageTo() == null ? item.pdfPage() : item.pdfPageTo();
            insert(job.courseId(), job.versionId(), number++, chapter, point, assetId, item.title(), kind,
                    item.content(), item.pdfPage(), pageTo, item.printedPageLabel(), origin(item),
                    quality, flagsJson, autoClassified);
        }
        if (number != first || replaceMarkdownChunks) invalidate(job.versionId());
    }

    /** 兼容无裁片参数的旧重载调用。 */
    void appendGenerated(DocumentRepository.Job job, List<ChunkData.Generated> values) {
        appendGenerated(job, values, List.of());
    }

    /** 根据原件页数新增带页码的图示、表格或补充正文候选。 */
    ChunkData.View create(long course, long document, long version, ChunkData.Create input,
                          ChunkData.Actor actor) throws IOException {
        var source = repo.version(course, document, version);
        var pages = checkPages(source, input.pdfPageFrom(), input.pdfPageTo());
        if (!Set.of("TEXT","FIGURE","TABLE").contains(input.kind())) throw invalid("请选择切片类型。");
        return transactions.execute(tx -> {
            repo.requireCourse(course, true);
            editable(course, document, version, false);
            checkAssignment(course, input.chapterId(), input.knowledgePointId(), false);
            String pageLabel = input.pdfPageFrom().equals(input.pdfPageTo())
                    ? pages.get(input.pdfPageFrom() - 1).printedPageLabel() : null;
            long id = insert(course, version, nextNumber(course, version), input.chapterId(), input.knowledgePointId(),
                    null, input.title().strip(), input.kind(), input.content().strip(), input.pdfPageFrom(), input.pdfPageTo(),
                    pageLabel, null, "PASS", null, false);
            invalidate(version);
            repo.audit(actor.id(), course, "CHUNK_CREATED", "KNOWLEDGE_CHUNK", id, actor.trace());
            return detail(course, id);
        });
    }

    /** 修改切片并递增修订号，清除自动归类标记并将质检状态恢复为正常，原审核结果随内容变更失效。 */
    ChunkData.View edit(long course, long chunk, ChunkData.Edit input, ChunkData.Actor actor) {
        return transactions.execute(tx -> {
            repo.requireCourse(course, true);
            var prior = detail(course, chunk);
            long version = Long.parseLong(prior.versionId());
            editable(course, Long.parseLong(prior.documentId()), version, false);
            revision(prior.revision(), input.expectedRevision());
            checkAssignment(course, input.chapterId(), input.knowledgePointId(), false);
            repo.db.update("""
                    UPDATE knowledge_chunk SET title=?,content=?,chapter_id=?,knowledge_point_id=?,
                      quality_status='PASS',auto_classified=0,review_status='PENDING_REVIEW',
                      review_note=NULL,revision=revision+1,updated_at=UTC_TIMESTAMP(3) WHERE course_id=? AND id=?
                    """, input.title().strip(), input.content().strip(), input.chapterId(), input.knowledgePointId(), course, chunk);
            invalidate(version);
            repo.audit(actor.id(), course, "CHUNK_UPDATED", "KNOWLEDGE_CHUNK", chunk, actor.trace());
            return detail(course, chunk);
        });
    }

    /** 审核、退回或停用候选，要求有效归属才能审核通过。 */
    ChunkData.View review(long course, long chunk, ChunkData.Review input, boolean disable,
                          String key, ChunkData.Actor actor) {
        String scope = "knowledge-chunk:" + chunk;
        String action = disable ? "CHUNK_DISABLE" : "CHUNK_REVIEW";
        String payload = digest(json.writeValueAsString(input));
        return transactions.execute(tx -> {
            repo.requireCourse(course, true);
            var current = detail(course, chunk);
            var receipt = repo.receipt(actor.id(), scope, action, digest(key));
            if (receipt != null) {
                if (!payload.equals(receipt.digest())) throw conflict("IDEMPOTENCY_CONFLICT", "请求键已用于其他审核操作。");
                return json.readValue(receipt.response(), ChunkData.View.class);
            }
            long version = Long.parseLong(current.versionId());
            editable(course, Long.parseLong(current.documentId()), version, false);
            revision(current.revision(), input.expectedRevision());
            if (!current.enabled()) throw conflict("CHUNK_DISABLED", "此切片已停用。");
            String next = current.reviewStatus();
            String reason = input.reason() == null ? null : input.reason().strip();
            if (!disable) {
                if ("APPROVE".equals(input.decision())) {
                    checkAssignment(course, id(current.chapterId()), id(current.knowledgePointId()), true);
                    next = "APPROVED";
                } else if ("RETURN".equals(input.decision()) && reason != null && !reason.isBlank()) {
                    next = "RETURNED";
                } else {
                    throw invalid("请选择审核动作，退回时请填写原因。");
                }
            }
            repo.db.update("""
                    UPDATE knowledge_chunk SET review_status=?,review_note=?,is_enabled=?,revision=revision+1,
                      updated_at=UTC_TIMESTAMP(3) WHERE course_id=? AND id=?
                    """, next, reason, !disable, course, chunk);
            invalidate(version);
            var result = detail(course, chunk);
            repo.recordReceipt(actor.id(), scope, action, digest(key), payload, result.chunkId(), json.writeValueAsString(result));
            repo.audit(actor.id(), course, action, "KNOWLEDGE_CHUNK", chunk, actor.trace());
            return result;
        });
    }

    /** 校验全部选中项后一次提交，任一项冲突时回滚整批并保留原状态。 */
    ChunkData.BatchResult batchReview(long course, long document, long version, ChunkData.BatchReview input,
                                      String key, ChunkData.Actor actor) {
        var selection = input.items().stream().sorted(Comparator.comparing(ChunkData.BatchItem::chunkId)).toList();
        String digest = digest(json.writeValueAsString(new ChunkData.BatchReview(
                input.decision(), selection, input.chapterId(), input.knowledgePointId())));
        String scope = "chunk-version:" + version;
        String action = "CHUNK_BATCH_" + input.decision().name();
        boolean approving = input.decision() == ChunkData.BatchDecision.APPROVE;
        return transactions.execute(tx -> {
            repo.requireCourse(course, true);
            repo.version(course, document, version);
            var prior = repo.receipt(actor.id(), scope, action, digest(key));
            if (prior != null) {
                if (!prior.digest().equals(digest)) {
                    throw conflict("IDEMPOTENCY_CONFLICT", "请求键已用于另一批切片。");
                }
                return json.readValue(prior.response(), ChunkData.BatchResult.class);
            }
            editable(course, document, version, false);
            var rows = selectedRows(course, version, selection);
            boolean assign = input.chapterId() != null || input.knowledgePointId() != null;
            if (assign && (!approving || input.chapterId() == null || input.knowledgePointId() == null)) {
                throw invalid("批量归类时须同时选择章节和知识点。");
            }
            var checked = new HashSet<Assignment>();
            var changes = new ArrayList<Object[]>();
            for (var item : selection) {
                var row = rows.get(item.chunkId().toString());
                if (row == null) throw DocumentError.missing();
                if (row.revision() != item.expectedRevision() || !row.enabled()) {
                    throw conflict("VERSION_CONFLICT", "至少一条选中切片已变更或停用，请刷新后重新选择。");
                }
                Long chapter = assign ? input.chapterId() : id(row.chapterId());
                Long point = assign ? input.knowledgePointId() : id(row.knowledgePointId());
                if (approving && checked.add(new Assignment(chapter, point))) {
                    checkAssignment(course, chapter, point, true);
                }
                changes.add(new Object[]{chapter, point, approving ? "APPROVED" : row.reviewStatus(),
                        approving ? null : row.reviewNote(), approving, course, version, item.chunkId()});
            }
            repo.db.batchUpdate("""
                    UPDATE knowledge_chunk SET chapter_id=?,knowledge_point_id=?,review_status=?,review_note=?,
                      is_enabled=?,revision=revision+1,updated_at=UTC_TIMESTAMP(3)
                    WHERE course_id=? AND document_version_id=? AND id=?
                    """, changes);
            invalidate(version);
            var result = new ChunkData.BatchResult(input.decision(), changes.size(),
                    selection.stream().map(item -> item.chunkId().toString()).toList());
            repo.recordReceipt(actor.id(), scope, action, digest(key), digest, Long.toString(version),
                    json.writeValueAsString(result));
            repo.audit(actor.id(), course, action, "DOCUMENT_VERSION", version, actor.trace());
            return result;
        });
    }

    /** 记录一组需要核验的章节及知识点，以便同一批中只检查一次。 */
    private record Assignment(Long chapter, Long point) {}

    /** 用已校验的参数读取当前版本的选中项，并拒绝重复标识。 */
    private java.util.Map<String, ChunkData.View> selectedRows(long course, long version, List<ChunkData.BatchItem> selection) {
        var ids = selection.stream().map(ChunkData.BatchItem::chunkId).distinct().toList();
        if (ids.size() != selection.size()) throw invalid("同一切片只能选择一次。");
        var args = new ArrayList<Object>(List.of(course, version));
        args.addAll(ids);
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        var rows = repo.db.query(SELECT + " WHERE k.course_id=? AND k.document_version_id=? AND k.id IN ("
                + placeholders + ")", ChunkService::row, args.toArray());
        var indexed = new LinkedHashMap<String, ChunkData.View>();
        for (var row : rows) indexed.put(row.chunkId(), row);
        return indexed;
    }

    /** 核对原件已解析、版本仍是候选且当前没有索引构建。 */
    private DocumentRepository.Version editable(long course, long document, long version, boolean allowActiveJob) {
        var current = repo.versions(course, document).stream().findFirst().orElseThrow(DocumentError::missing);
        if (current.id() != version || !("ACTIVE".equals(current.availability()))
                || current.parsedKey() == null || Objects.equals(current.currentVersionId(), version)
                || Set.of("BUILDING", "READY").contains(current.indexStatus())) {
            throw conflict("VERSION_NOT_EDITABLE", "请选择已解析且尚未发布或建立索引的最新候选版本。");
        }
        if (!allowActiveJob && active(repo.chunkJob(course, version))) {
            throw conflict("CHUNK_JOB_ACTIVE", "请等待本批候选生成完成后再校对。");
        }
        return current;
    }

    /** 检查候选来源页序，确保区间覆盖的是已保存解析页。 */
    private List<DocumentData.ParsedPage> checkPages(DocumentRepository.Version source, int from, int to) throws IOException {
        var pages = files.readPages(source.parsedKey());
        if (from < 1 || from > to || to > pages.size()) throw invalid("页范围超出了此 PDF 的实际页数。");
        return pages;
    }

    /** 写入一个候选切片并分配数据库切片标识，包含可选裁片关联、质检分级和自动归类标记。 */
    private long insert(long course, long version, int number, Long chapter, Long point, Long assetId, String title, String kind,
                        String content, int from, int to, String pageLabel, String origin,
                        String qualityStatus, String qualityFlagsJson, boolean autoClassified) {
        return repo.insert("""
                INSERT INTO knowledge_chunk(course_id,document_version_id,chapter_id,knowledge_point_id,asset_id,chunk_no,
                  title,kind,content,pdf_page_from,pdf_page_to,printed_page_label,origin_key,
                  quality_status,quality_flags_json,auto_classified,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,CAST(? AS JSON),?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, course, version, chapter, point, assetId, number, title, kind, content, from, to, pageLabel, origin,
                qualityStatus, qualityFlagsJson, autoClassified);
    }

    /** 预加载当前课程全部启用章节及所属启用知识点映射表，避免大批量生成切片时出现 N+1 查询。 */
    private Map<Long, Set<Long>> loadActiveOutline(long courseId) {
        Map<Long, Set<Long>> outline = new LinkedHashMap<>();
        repo.db.query("SELECT id FROM chapter WHERE course_id=? AND status='ACTIVE'",
                rs -> { outline.put(rs.getLong("id"), new HashSet<>()); }, courseId);
        if (outline.isEmpty()) return outline;
        repo.db.query("SELECT chapter_id, id FROM knowledge_point WHERE course_id=? AND status='ACTIVE'",
                rs -> {
                    var points = outline.get(rs.getLong("chapter_id"));
                    if (points != null) points.add(rs.getLong("id"));
                }, courseId);
        return outline;
    }

    /** 基于预加载映射校验 AI 推荐的章节与知识点确实属于当前课程且处于启用状态，不合法时返回 false 以便安全回退。 */
    private static boolean isValidAssignment(Map<Long, Set<Long>> activeOutline, Long chapter, Long point) {
        if (chapter == null) return false;
        Set<Long> points = activeOutline.get(chapter);
        if (points == null) return false;
        return point == null || points.contains(point);
    }

    /** 在已锁定课程的事务中分配版本内下一个切片序号。 */
    private int nextNumber(long course, long version) {
        return repo.db.queryForObject("""
                SELECT COALESCE(MAX(chunk_no),0)+1 FROM knowledge_chunk WHERE course_id=? AND document_version_id=?
                """, Integer.class, course, version);
    }

    /** 默认继承仍启用的资料章节，具体知识点由管理员确认。 */
    private Long defaultChapter(DocumentRepository.Version version) {
        if (version.chapterId() == null) return null;
        return repo.db.queryForObject("SELECT EXISTS(SELECT 1 FROM chapter WHERE course_id=? AND id=? AND status='ACTIVE')",
                Boolean.class, version.courseId(), version.chapterId()) ? version.chapterId() : null;
    }

    /** 核对章节和知识点与切片在同一课程，审核通过需填写两项有效归属。 */
    private void checkAssignment(long course, Long chapter, Long point, boolean required) {
        if (chapter == null && (point != null || required) || required && point == null) {
            throw invalid("请先选择所属章节，再选择该章节的知识点。");
        }
        if (chapter != null && repo.db.queryForList(
                "SELECT id FROM chapter WHERE course_id=? AND id=? AND status='ACTIVE'", Long.class, course, chapter).isEmpty()) {
            throw invalid("请选择当前课程中启用的章节。");
        }
        if (point != null && repo.db.queryForList("""
                SELECT id FROM knowledge_point WHERE course_id=? AND chapter_id=? AND id=? AND status='ACTIVE'
                """, Long.class, course, chapter, point).isEmpty()) {
            throw invalid("请选择该章节中启用的知识点。");
        }
    }

    /** 让资料版本重新进入待审核状态，避免本次切片变更沿用旧索引。 */
    private void invalidate(long version) {
        repo.db.update("""
                UPDATE document_version SET revision=revision+1,review_status='PENDING_REVIEW',
                  index_status='NOT_READY',updated_at=UTC_TIMESTAMP(3) WHERE id=?
                """, version);
    }

    /** 判断当前后台任务尚未结束。 */
    private static boolean active(DocumentRepository.Job job) {
        return job != null && Set.of("PENDING", "QUEUED", "RUNNING").contains(job.status());
    }

    /** 使用物理页序和该页局部段号标记自动切片来源。 */
    private static String origin(ChunkData.Generated item) {
        return item.pdfPage() + ":" + item.ordinal();
    }

    /** 拒绝基于旧修订号的切片更新或任务请求。 */
    private static void revision(int current, int expected) {
        if (current != expected) throw conflict("VERSION_CONFLICT", "内容已变更，请刷新后再操作。");
    }

    /** 映射切片字段，保留旧记录可能为空的标题、裁片标识与质检标签列表。 */
    private static ChunkData.View row(ResultSet row, int index) throws SQLException {
        return new ChunkData.View(row.getString("id"), row.getString("course_id"), row.getString("document_id"),
                row.getString("document_version_id"), row.getString("chapter_id"), row.getString("knowledge_point_id"),
                row.getString("asset_id"), row.getString("title"), row.getString("kind"), row.getString("content"),
                row.getInt("pdf_page_from"), row.getInt("pdf_page_to"), row.getString("printed_page_label"),
                row.getString("quality_status"), parseFlags(row.getString("quality_flags_json")),
                row.getBoolean("auto_classified"), row.getString("review_status"),
                row.getString("review_note"), row.getBoolean("is_enabled"), row.getInt("revision"));
    }

    /** 将数据库中存储的 JSON 字符串数组解析为质检标签列表。 */
    private static List<String> parseFlags(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            String[] values = FLAGS_JSON.readValue(raw, String[].class);
            return values == null ? List.of() : List.of(values);
        } catch (Exception ex) {
            return List.of();
        }
    }

    /** 将可空的浏览器标识转换为数据库主键。 */
    private static Long id(String value) {
        return value == null ? null : Long.valueOf(value);
    }

    /** 计算需要持久化的请求摘要。 */
    private static String digest(String value) {
        return DocumentFiles.digest(value.getBytes(StandardCharsets.UTF_8));
    }

    /** 构造输入不符合切片规则时的标准错误。 */
    private static DocumentError invalid(String message) {
        return new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", message);
    }

    /** 构造候选版本或任务状态冲突。 */
    private static DocumentError conflict(String code, String message) {
        return new DocumentError(HttpStatus.CONFLICT, code, message);
    }
}
