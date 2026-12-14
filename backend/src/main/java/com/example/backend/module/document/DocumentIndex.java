package com.example.backend.module.document;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/** 管理候选资料的整体审核、索引清单和正式发布指针。 */
@Service
class DocumentIndex {
    private static final int MAX_CHUNKS = 2000;
    private static final Set<Integer> DIMENSIONS = Set.of(64, 128, 256, 512, 768, 1024, 1536, 2048);
    private final DocumentRepository repo;
    private final DocumentService documents;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    /** 注入业务库、资料响应、事务和摘要序列化依赖。 */
    DocumentIndex(DocumentRepository repo, DocumentService documents, TransactionTemplate transactions, ObjectMapper json) {
        this.repo = repo;
        this.documents = documents;
        this.transactions = transactions;
        this.json = json;
    }

    /** 接收候选版本审核决定和对应的并发修订号。 */
    record Review(@NotBlank String decision, @Size(max = 512) String reason, @NotNull @Positive Integer expectedRevision) {}

    /** 将构建和发布请求绑定到所见版本修订。 */
    record Revision(@NotNull @Positive Integer expectedRevision) {}

    /** 接收构建索引请求的修订号及可选的索引就绪自动发布标记。 */
    record Enqueue(@NotNull @Positive Integer expectedRevision, Boolean autoPublishOnReady) {}

    /** 接收一键极简审核发布请求的修订号、兜底目录归属及告警包含策略。 */
    record ApproveAndPublish(@NotNull @Positive Integer expectedRevision,
                             @Positive Long defaultChapterId, @Positive Long defaultKnowledgePointId,
                             Boolean includeWarnings) {}

    /** 接收资料下架请求的修订号及可选下架原因。 */
    record Unpublish(@NotNull @Positive Integer expectedRevision, @Size(max = 500) String reason) {}

    /** 表示待写入两路索引的同一条切片及其原页来源。 */
    record Item(String chunkId, String chapterId, String knowledgePointId, String title, String content,
                String kind, int pdfPageFrom, int pdfPageTo, String printedPageLabel) {}

    /** 表示一次尝试经租约取得的完整资料范围。 */
    record Manifest(String courseId, String documentId, String versionId, String title, String digest, List<Item> items) {}

    /** 记录 AI 服务实际写入的两路覆盖范围、模型与向量维度。 */
    record Coverage(String manifestDigest, String embeddingModel, int dimensions, List<String> vectorChunkIds,
                    List<String> bm25ChunkIds) {}

    /** 确认拟发布切片已全部通过，或退回资料供管理员修正。 */
    DocumentData.VersionView review(long course, long document, long version, Review input, ChunkData.Actor actor, String key) {
        return write(course, document, version, actor, key, "DOCUMENT_REVIEW", input, DocumentData.VersionView.class, () -> {
            var row = candidate(course, document, version, input.expectedRevision());
            if ("BUILDING".equals(row.indexStatus()) || active(repo.chunkJob(course, version))) {
                throw conflict("DOCUMENT_BUSY", "请等待当前资料任务结束。");
            }
            String note = input.reason() == null ? null : input.reason().strip();
            String next;
            switch (input.decision()) {
                case "APPROVE" -> {
                    if (!Set.of("PENDING_REVIEW", "RETURNED").contains(row.reviewStatus())) {
                        throw conflict("INVALID_REVIEW_STATE", "此版本当前不能提交审核通过。");
                    }
                    manifest(row);
                    next = "APPROVED";
                    note = null;
                }
                case "RETURN" -> {
                    if (note == null || note.isBlank()) throw invalid("请填写资料退回原因。");
                    next = "RETURNED";
                }
                default -> throw invalid("请选择通过或退回。");
            }
            repo.db.update("""
                    UPDATE document_version SET review_status=?,review_note=?,index_status='NOT_READY',
                      indexed_at=NULL,revision=revision+1 WHERE id=?
                    """, next, note, version);
            return documents.version(course, document, version);
        });
    }

    /** 创建索引任务并锁定经过审核与授权校验的清单摘要，可选在两路就绪后自动切换发布版本。 */
    DocumentData.JobView enqueue(long course, long document, long version, Enqueue input, ChunkData.Actor actor, String key) {
        return write(course, document, version, actor, key, "DOCUMENT_INDEX", input, DocumentData.JobView.class, () -> {
            var row = candidate(course, document, version, input.expectedRevision());
            if (!"APPROVED".equals(row.reviewStatus()) || Set.of("BUILDING", "READY").contains(row.indexStatus())) {
                throw conflict("INDEX_NOT_BUILDABLE", "请先通过资料审核，并确认未在构建或已就绪。");
            }
            requireAuthorization(row);
            var manifest = manifest(row);
            boolean autoPublish = Boolean.TRUE.equals(input.autoPublishOnReady());
            return queueIndexJob(course, version, row.revision() + 1, manifest.digest(), autoPublish);
        });
    }

    /** 极简审核快捷入口：在无阻断错误且归属完备后，一次批量批准切片、通过版本审核并派发索引就绪自动发布任务。 */
    DocumentData.JobView approveAndPublish(long course, long document, long version, ApproveAndPublish input,
                                           ChunkData.Actor actor, String key) {
        return write(course, document, version, actor, key, "DOCUMENT_APPROVE_AND_PUBLISH", input,
                DocumentData.JobView.class, () -> {
                    var row = candidate(course, document, version, input.expectedRevision());
                    if ("BUILDING".equals(row.indexStatus()) || active(repo.chunkJob(course, version))) {
                        throw conflict("DOCUMENT_BUSY", "请等待当前资料任务结束。");
                    }
                    if (!Set.of("PENDING_REVIEW", "RETURNED", "APPROVED").contains(row.reviewStatus())) {
                        throw conflict("INVALID_REVIEW_STATE", "此版本当前不能提交一键审核发布。");
                    }
                    requireAuthorization(row);
                    boolean allowWarnings = !Boolean.FALSE.equals(input.includeWarnings());
                    boolean hasDefault = input.defaultChapterId() != null || input.defaultKnowledgePointId() != null;
                    if (hasDefault) {
                        if (input.defaultChapterId() == null || input.defaultKnowledgePointId() == null) {
                            throw invalid("指定兜底归属时须同时选择章节和知识点。");
                        }
                        if (repo.db.queryForList("""
                                SELECT id FROM knowledge_point
                                WHERE course_id=? AND chapter_id=? AND id=? AND status='ACTIVE'
                                """, Long.class, course, input.defaultChapterId(), input.defaultKnowledgePointId()).isEmpty()) {
                            throw invalid("兜底章节或知识点不属于当前课程或已停用。");
                        }
                    }

                    // 校验所有启用切片的质检状态与目录归属，并为尚未通过的切片准备批量更新
                    var updates = new java.util.ArrayList<Object[]>();
                    var rows = repo.db.query("""
                            SELECT k.id, k.chapter_id, k.knowledge_point_id, k.quality_status, k.review_status,
                              ch.status AS chapter_status, p.status AS point_status
                            FROM knowledge_chunk k
                            LEFT JOIN chapter ch ON ch.course_id=k.course_id AND ch.id=k.chapter_id
                            LEFT JOIN knowledge_point p ON p.course_id=k.course_id AND p.chapter_id=k.chapter_id AND p.id=k.knowledge_point_id
                            WHERE k.course_id=? AND k.document_version_id=? AND k.is_enabled=1
                            ORDER BY k.id
                            """, (rs, n) -> new Object[]{
                            rs.getLong("id"), rs.getObject("chapter_id", Long.class),
                            rs.getObject("knowledge_point_id", Long.class), rs.getString("quality_status"),
                            rs.getString("review_status"), rs.getString("chapter_status"), rs.getString("point_status")
                    }, course, version);
                    if (rows.isEmpty()) {
                        throw invalid("资料须至少有一条启用切片，无法执行一键发布。");
                    }
                    for (var item : rows) {
                        long chunkId = (Long) item[0];
                        Long chapterId = (Long) item[1];
                        Long pointId = (Long) item[2];
                        String quality = (String) item[3];
                        String reviewState = (String) item[4];
                        boolean assignedOk = chapterId != null && pointId != null
                                && "ACTIVE".equals(item[5]) && "ACTIVE".equals(item[6]);
                        if ("ERROR".equals(quality)) {
                            throw invalid("仍存在错误级（ERROR）切片，请先修正或停用后再一键发布。");
                        }
                        if (!allowWarnings && "WARNING".equals(quality) && !"APPROVED".equals(reviewState)) {
                            throw invalid("仍存在未审核的告警（WARNING）切片，请先抽检复核。");
                        }
                        if (!assignedOk) {
                            if (!hasDefault) {
                                throw invalid("存在尚未归属有效章节和知识点的切片，请先归类或指定兜底章节与知识点。");
                            }
                            chapterId = input.defaultChapterId();
                            pointId = input.defaultKnowledgePointId();
                        }
                        if (!"APPROVED".equals(reviewState) || !assignedOk) {
                            updates.add(new Object[]{chapterId, pointId, course, version, chunkId});
                        }
                    }
                    if (!updates.isEmpty()) {
                        repo.db.batchUpdate("""
                                UPDATE knowledge_chunk
                                SET chapter_id=?, knowledge_point_id=?, review_status='APPROVED', review_note=NULL,
                                  revision=revision+1, updated_at=UTC_TIMESTAMP(3)
                                WHERE course_id=? AND document_version_id=? AND id=?
                                """, updates);
                    }
                    repo.db.update("""
                            UPDATE document_version SET review_status='APPROVED', review_note=NULL,
                              index_status='NOT_READY', indexed_at=NULL, updated_at=UTC_TIMESTAMP(3)
                            WHERE id=?
                            """, version);
                    var manifest = manifest(repo.version(course, document, version));
                    return queueIndexJob(course, version, row.revision() + 1, manifest.digest(), true);
                });
    }

    /** 持久化或重置索引任务，并同步版本的构建中状态与自动发布标志。 */
    private DocumentData.JobView queueIndexJob(long course, long version, int nextRevision, String digest, boolean autoPublish) {
        var prior = repo.indexJob(course, version);
        long id;
        if (prior == null) {
            id = repo.insert("""
                    INSERT INTO document_job(course_id,document_version_id,job_type,status,expected_revision,input_digest)
                    VALUES (?,?,'INDEX','QUEUED',?,?)
                    """, course, version, nextRevision, digest);
        } else {
            id = prior.id();
            repo.db.update("""
                    UPDATE document_job SET status='QUEUED',attempt_no=attempt_no+1,expected_revision=?,
                      input_digest=?,index_result=NULL,result_digest=NULL,lease_expires_at=NULL,claimed_at=NULL,
                      finished_at=NULL,error_code=NULL,error_summary=NULL WHERE id=?
                    """, nextRevision, digest, id);
        }
        repo.db.update("""
                UPDATE document_version SET index_status='BUILDING', auto_publish_on_index_ready=?, revision=?
                WHERE id=?
                """, autoPublish, nextRevision, version);
        return DocumentRepository.view(repo.job(id, false));
    }

    /** 使索引完整的候选原子生效，先前版本在切换前继续可用。 */
    DocumentData.VersionView publish(long course, long document, long version, Revision input, ChunkData.Actor actor, String key) {
        return write(course, document, version, actor, key, "DOCUMENT_PUBLISH", input, DocumentData.VersionView.class, () -> {
            var row = candidate(course, document, version, input.expectedRevision());
            var job = repo.indexJob(course, version);
            if (!"APPROVED".equals(row.reviewStatus()) || !"READY".equals(row.indexStatus())
                    || job == null || !"SUCCEEDED".equals(job.status())) {
                throw conflict("INDEX_NOT_READY", "Chroma 与 BM25 均就绪后才能发布资料。");
            }
            checkedManifest(job);
            repo.db.update("UPDATE course_document SET current_version_id=? WHERE course_id=? AND id=?", version, course, document);
            repo.db.update("UPDATE document_version SET revision=revision+1 WHERE id=?", version);
            return documents.version(course, document, version);
        });
    }

    /** 事务内撤销正式版本指针并可选记录下架原因，已建索引产物继续保留。 */
    DocumentData.VersionView unpublish(long course, long document, Unpublish input, ChunkData.Actor actor, String key) {
        return write(course, document, document, actor, key, "DOCUMENT_UNPUBLISH", input, DocumentData.VersionView.class, () -> {
            var versions = repo.versions(course, document);
            if (versions.isEmpty() || versions.get(0).currentVersionId() == null) throw DocumentError.missing();
            long version = versions.get(0).currentVersionId();
            var row = repo.version(course, document, version);
            if (row.revision() != input.expectedRevision()) {
                throw conflict("VERSION_CONFLICT", "正式版本已变化，请刷新后重试。");
            }
            String note = input.reason() == null || input.reason().isBlank() ? null : input.reason().strip();
            repo.db.update("UPDATE course_document SET current_version_id=NULL WHERE course_id=? AND id=?", course, document);
            if (note != null) {
                repo.db.update("UPDATE document_version SET review_note=?,revision=revision+1 WHERE id=?", note, version);
            } else {
                repo.db.update("UPDATE document_version SET revision=revision+1 WHERE id=?", version);
            }
            return documents.version(course, document, version);
        });
    }

    /** 重新核对授权与受理时的切片摘要，阻止失效清单进入模型或正式范围。 */
    Manifest checkedManifest(DocumentRepository.Job job) {
        var version = repo.version(job.courseId(), job.documentId(), job.versionId());
        requireAuthorization(version);
        var manifest = manifest(version);
        if (!"APPROVED".equals(version.reviewStatus()) || !manifest.digest().equals(job.inputDigest())) {
            throw conflict("INDEX_SCOPE_CHANGED", "资料审核范围已变更，请重新构建索引。");
        }
        return manifest;
    }

    /** 核验两路均准确覆盖已冻结的范围，并记录索引所用配置。 */
    String verifyCoverage(DocumentRepository.Job job, Coverage coverage) {
        var manifest = checkedManifest(job);
        var ids = manifest.items().stream().map(Item::chunkId).toList();
        if (coverage == null || !manifest.digest().equals(coverage.manifestDigest())
                || !"text-embedding-v4".equals(coverage.embeddingModel()) || !DIMENSIONS.contains(coverage.dimensions())
                || !ids.equals(coverage.vectorChunkIds()) || !ids.equals(coverage.bm25ChunkIds())) {
            throw invalid("向量索引和关键词语料必须覆盖相同的审核切片。");
        }
        return json.writeValueAsString(coverage);
    }

    /** 校验所有启用切片均通过并属于启用目录，并生成顺序稳定的可核验清单。 */
    private Manifest manifest(DocumentRepository.Version row) {
        var items = repo.db.query("""
                SELECT k.id,k.chapter_id,k.knowledge_point_id,k.title,k.content,k.kind,k.pdf_page_from,k.pdf_page_to,
                  k.printed_page_label,k.review_status,ch.status AS chapter_status,p.status AS point_status
                FROM knowledge_chunk k
                LEFT JOIN chapter ch ON ch.course_id=k.course_id AND ch.id=k.chapter_id
                LEFT JOIN knowledge_point p ON p.course_id=k.course_id AND p.chapter_id=k.chapter_id AND p.id=k.knowledge_point_id
                WHERE k.course_id=? AND k.document_version_id=? AND k.is_enabled=1 ORDER BY k.id LIMIT ?
                """, (rs, n) -> {
            String content = rs.getString("content");
            if (!"APPROVED".equals(rs.getString("review_status")) || !"ACTIVE".equals(rs.getString("chapter_status"))
                    || !"ACTIVE".equals(rs.getString("point_status")) || content == null || content.isBlank()
                    || content.length() > 8000 || rs.getInt("pdf_page_from") <= 0
                    || rs.getInt("pdf_page_to") < rs.getInt("pdf_page_from")) {
                throw invalid("请先校对所有启用切片，审核通过并关联有效章节和知识点，或停用不需要的切片。");
            }
            return new Item(rs.getString("id"), rs.getString("chapter_id"), rs.getString("knowledge_point_id"),
                    rs.getString("title"), content, rs.getString("kind"), rs.getInt("pdf_page_from"),
                    rs.getInt("pdf_page_to"), rs.getString("printed_page_label"));
        }, row.courseId(), row.id(), MAX_CHUNKS + 1);
        if (items.isEmpty() || items.size() > MAX_CHUNKS) {
            throw invalid("资料须至少有一条有效切片，单个版本最多构建 2000 条切片。");
        }
        String digest = digest(json.writeValueAsString(List.of(row.courseId(), row.documentId(), row.id(), row.title(), items)));
        return new Manifest(Long.toString(row.courseId()), Long.toString(row.documentId()), Long.toString(row.id()),
                row.title(), digest, items);
    }

    /** 检查所见版本仍是当前未发布的最新候选。 */
    private DocumentRepository.Version candidate(long course, long document, long version, int revision) {
        repo.version(course, document, version);
        var current = repo.versions(course, document).get(0);
        if (current.id() != version || current.parsedKey() == null || !"ACTIVE".equals(current.availability())
                || Objects.equals(current.currentVersionId(), version)) {
            throw conflict("VERSION_NOT_EDITABLE", "请选择已解析且尚未发布的最新候选版本。");
        }
        if (current.revision() != revision) throw conflict("VERSION_CONFLICT", "版本已变化，请刷新后重试。");
        return current;
    }

    /** 只允许获准交给第三方处理的文本进入百炼索引流程。 */
    private static void requireAuthorization(DocumentRepository.Version version) {
        if (!version.scope().externalTextProcessingAllowed()) {
            throw new DocumentError(HttpStatus.FORBIDDEN, "EXTERNAL_TEXT_NOT_ALLOWED", "资料未获准进行第三方文本处理。");
        }
    }

    /** 把业务写入、审核审计和幂等回执放在同一事务。 */
    private <T> T write(long course, long document, long version, ChunkData.Actor actor, String key, String action,
                        Object request, Class<T> responseType, Supplier<T> operation) {
        boolean wholeDocument = "DOCUMENT_UNPUBLISH".equals(action);
        String scope = (wholeDocument ? "document:" : "document-version:") + version;
        String keyDigest = digest(key);
        String requestDigest = digest(json.writeValueAsString(request));
        return transactions.execute(status -> {
            repo.requireCourse(course, true);
            if (!wholeDocument) repo.version(course, document, version);
            var prior = repo.receipt(actor.id(), scope, action, keyDigest);
            if (prior != null) {
                if (!requestDigest.equals(prior.digest())) throw conflict("IDEMPOTENCY_CONFLICT", "该请求键已使用。");
                return json.readValue(prior.response(), responseType);
            }
            T result = operation.get();
            repo.recordReceipt(actor.id(), scope, action, keyDigest, requestDigest, Long.toString(version),
                    json.writeValueAsString(result));
            repo.audit(actor.id(), course, action, wholeDocument ? "DOCUMENT" : "DOCUMENT_VERSION", version, actor.trace());
            return result;
        });
    }

    /** 判断切片生成任务是否仍在队列中或执行中。 */
    private static boolean active(DocumentRepository.Job job) {
        return job != null && Set.of("PENDING", "QUEUED", "RUNNING").contains(job.status());
    }

    /** 计算清单和幂等请求的摘要。 */
    static String digest(String value) {
        return DocumentFiles.digest(value.getBytes(StandardCharsets.UTF_8));
    }

    /** 返回资料内容或索引产物校验失败。 */
    private static DocumentError invalid(String message) {
        return new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_DOCUMENT_INDEX", message);
    }

    /** 返回当前状态或版本不允许执行操作的冲突。 */
    private static DocumentError conflict(String code, String message) {
        return new DocumentError(HttpStatus.CONFLICT, code, message);
    }
}
