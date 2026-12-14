package com.example.backend.module.document;

import com.example.backend.config.AppProperties;
import com.example.backend.common.web.RequestIdFilter;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.multipart.MultipartFile;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.ObjectMapper;
import java.util.UUID;

/** 轮询已持久化的 PDF 解析任务，并校验 FastAPI 对当前尝试的回报。 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class DocumentJobs {
    static final String LEASE_HEADER = "X-Job-Lease";
    private static final Map<String, String> FAILURE_MESSAGES = Map.ofEntries(
            Map.entry("PDF_INVALID", "PDF 无法打开或文件结构损坏，请检查原件。"),
            Map.entry("PDF_ENCRYPTED", "PDF 需要密码，请上传可直接读取的版本。"),
            Map.entry("PDF_NO_TEXT", "未提取到可用正文，请上传文本型资料。"),
            Map.entry("PDF_LIMIT_EXCEEDED", "文档页数或提取内容超过本地解析上限。"),
            Map.entry("DOCUMENT_INVALID", "资料格式损坏或编码不受支持，请核对原件。"),
            Map.entry("OFFICE_CONVERTER_UNAVAILABLE", "后台未检测到 LibreOffice 转码环境，安装后可点击重试。"),
            Map.entry("OFFICE_CONVERT_FAILED", "Office 课件转码预览 PDF 失败或超时，可重试或改传 PDF。"),
            Map.entry("DOCMIND_CONFIGURATION", "未配置阿里云文档智能 AccessKey，无法转换标准 Markdown。"),
            Map.entry("DOCMIND_UNAVAILABLE", "阿里云文档智能服务暂时不可用或网络超时，可稍后重试。"),
            Map.entry("DOCMIND_FAILED", "阿里云文档智能解析失败，请核对文件或缩减目标页后重试。"),
            Map.entry("EXTERNAL_TEXT_NOT_ALLOWED", "当前版本未开启第三方文本处理授权，禁止外发转换标准 Markdown。"),
            Map.entry("CHUNK_NO_CONTENT", "所选页没有可生成的正文，可改选页范围或手工添加说明。"),
            Map.entry("PARSER_UNAVAILABLE", "解析服务未能完成本次文件处理，可重试。"),
            Map.entry("INDEX_CONFIGURATION", "请检查 AI 服务的百炼配置、模型权限与额度后重试。"),
            Map.entry("INDEX_UNAVAILABLE", "索引构建服务未完成，请检查 AI 服务连接后重试。"),
            Map.entry("INDEX_SCOPE_CHANGED", "资料的授权或切片归属已变化，请重新核对后构建。"));
    private final DocumentRepository repo;
    private final DocumentFiles files;
    private final TransactionTemplate transactions;
    private final RestClient ai;
    private final AppProperties config;
    private final boolean enabled;
    private final ChunkService chunks;
    private final ObjectMapper json;
    private final int leaseSeconds;
    private final int indexLeaseSeconds;
    private final DocumentIndex index;

    /** 注入后台任务开关、租约时长和内部 HTTP 客户端。 */
    DocumentJobs(DocumentRepository repo, DocumentFiles files, TransactionTemplate transactions, RestClient ai,
                 AppProperties config, ChunkService chunks, ObjectMapper json, @Value("${app.document-jobs.enabled}") boolean enabled,
                 @Value("${app.document-jobs.lease-seconds}") int leaseSeconds,
                 @Value("${app.document-jobs.index-lease-seconds}") int indexLeaseSeconds, DocumentIndex index) {
        if (leaseSeconds < 15) throw new IllegalArgumentException("PDF 解析任务租约至少为 15 秒。");
        this.repo = repo;
        this.files = files;
        this.transactions = transactions;
        this.ai = ai;
        this.config = config;
        this.chunks = chunks;
        this.json = json;
        this.enabled = enabled;
        this.leaseSeconds = leaseSeconds;
        this.indexLeaseSeconds = indexLeaseSeconds;
        this.index = index;
    }

    /** 标记超期任务，领取下一条待处理记录，并在数据库事务之外派发。 */
    @Scheduled(fixedDelayString = "${app.document-jobs.poll-ms}")
    public void poll() {
        if (!enabled) return;
        releaseExpiredJobs();
        var claimed = transactions.execute(status -> claim());
        if (claimed == null) return;
        try {
            var response = ai.put().uri("/internal/v1/document-jobs/{id}/attempts/{attempt}", claimed.id(), claimed.attempt())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + config.getAi().getOutboundToken())
                    .header(LEASE_HEADER, leaseToken(claimed))
                    .header(RequestIdFilter.HEADER_NAME, "doc-" + UUID.randomUUID())
                    .body(dispatch(claimed)).retrieve().toBodilessEntity();
            if (!HttpStatus.ACCEPTED.equals(response.getStatusCode())) failDispatch(claimed);
        } catch (RestClientException ex) {
            LoggerFactory.getLogger(DocumentJobs.class).warn("资料任务派发失败，任务 {} 尝试 {}", claimed.id(), claimed.attempt());
            failDispatch(claimed);
        }
    }

    /** 返回当前租约允许读取的任务清单。 */
    DocumentData.Dispatch input(long id, int attempt, String credential) {
        var job = repo.job(id, false);
        validateActive(job, attempt, credential);
        return dispatch(job);
    }

    /** 返回当前尝试有权读取的原件；转标准 Markdown 或切片任务若已生成预览 PDF，则优先下发转码后的 PDF。 */
    DocumentService.PreviewResource original(long id, int attempt, String credential) {
        var job = repo.job(id, false);
        validateActive(job, attempt, credential);
        if ("INDEX".equals(job.type())) throw DocumentError.stale();
        boolean usePreviewPdf = ("RECHUNK".equals(job.type()) || "CONVERT_MD".equals(job.type())) && job.previewKey() != null;
        String key = usePreviewPdf ? job.previewKey() : job.originalKey();
        String fmt = usePreviewPdf ? "PDF" : job.sourceFormat();
        String ext = key.contains(".") ? key.substring(key.lastIndexOf('.')) : ".pdf";
        return new DocumentService.PreviewResource(files.original(key), DocumentFiles.mediaTypeForKey(key), "document" + ext, fmt);
    }

    /** 为当前切分尝试读取已保存的标准 Markdown 文稿资源。 */
    DocumentService.PreviewResource markdown(long id, int attempt, String credential) {
        var job = repo.job(id, false);
        validateActive(job, attempt, credential);
        if ("INDEX".equals(job.type())) throw DocumentError.stale();
        return new DocumentService.PreviewResource(files.markdownResource(job.markdownKey()),
                new org.springframework.http.MediaType("text", "markdown", StandardCharsets.UTF_8),
                "document.md", "MD");
    }

    /** 下发当前索引尝试允许处理的切片，不提供 PDF 原件。 */
    DocumentIndex.Manifest indexInput(long id, int attempt, String credential) {
        return transactions.execute(status -> {
            var current = repo.job(id, false);
            repo.requireCourse(current.courseId(), true);
            var job = repo.job(id, true);
            validateActive(job, attempt, credential);
            if (!"INDEX".equals(job.type())) throw DocumentError.stale();
            return index.checkedManifest(job);
        });
    }

    /** 接收索引结果，在事务中核对两路覆盖并更新就绪状态。 */
    private DocumentData.JobView completeIndex(DocumentRepository.Job current, int attempt, String credential,
                                                DocumentData.Completion result) {
        boolean succeeded = "SUCCEEDED".equals(result.outcome());
        String failure = result.errorCode();
        if (succeeded ? failure != null || result.indexCoverage() == null
                : !"FAILED".equals(result.outcome()) || result.indexCoverage() != null || failure == null
                    || !Set.of("INDEX_CONFIGURATION", "INDEX_UNAVAILABLE", "INDEX_SCOPE_CHANGED").contains(failure)) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_JOB_RESULT", "索引任务结果格式无效。");
        }
        String digest = DocumentIndex.digest(json.writeValueAsString(result));
        return transactions.execute(status -> {
            repo.requireCourse(current.courseId(), true);
            var job = repo.job(current.id(), true);
            validateResultScope(job, attempt, credential, result);
            if (job.resultDigest() != null) {
                if (!job.resultDigest().equals(digest)) {
                    throw new DocumentError(HttpStatus.CONFLICT, "RESULT_CONFLICT", "此索引尝试已记录其他结果。");
                }
                return DocumentRepository.view(job);
            }
            validateActive(job, attempt, credential);
            String coverage = succeeded ? index.verifyCoverage(job, result.indexCoverage()) : null;
            repo.db.update("""
                    UPDATE document_version SET index_status=?,indexed_at=IF(?='READY',UTC_TIMESTAMP(3),NULL)
                    WHERE course_id=? AND id=?
                    """, succeeded ? "READY" : "FAILED", succeeded ? "READY" : "FAILED", job.courseId(), job.versionId());
            repo.db.update("""
                    UPDATE document_job SET status=?,finished_at=UTC_TIMESTAMP(3),error_code=?,error_summary=?,
                      result_digest=?,index_result=CAST(? AS JSON) WHERE id=?
                    """, result.outcome(), failure, failure == null ? null : FAILURE_MESSAGES.get(failure),
                    digest, coverage, job.id());
            if (succeeded && job.autoPublishOnIndexReady() && job.candidate()) {
                repo.db.update("UPDATE course_document SET current_version_id=? WHERE course_id=? AND id=?",
                        job.versionId(), job.courseId(), job.documentId());
                repo.db.update("""
                        UPDATE document_version SET auto_publish_on_index_ready=0, revision=revision+1,
                          updated_at=UTC_TIMESTAMP(3) WHERE course_id=? AND id=?
                        """, job.courseId(), job.versionId());
                repo.db.update("""
                        INSERT INTO audit_event(actor_id, course_id, action, target_type, target_id, result_status, trace_id)
                        SELECT COALESCE((SELECT actor_id FROM audit_event
                                WHERE course_id=? AND target_id=? AND action IN ('DOCUMENT_APPROVE_AND_PUBLISH', 'DOCUMENT_INDEX')
                                ORDER BY id DESC LIMIT 1), (SELECT id FROM app_user WHERE role='ADMIN' ORDER BY id LIMIT 1)),
                          ?, 'DOCUMENT_AUTO_PUBLISH', 'DOCUMENT_VERSION', ?, 'SUCCEEDED', ?
                        """, job.courseId(), Long.toString(job.versionId()), job.courseId(),
                        Long.toString(job.versionId()), "job-" + job.id() + "-" + job.attempt());
            }
            return DocumentRepository.view(repo.job(job.id(), true));
        });
    }

    /** 兼容四类文件部件的旧重载调用。 */
    DocumentData.JobView complete(long id, int attempt, String credential, DocumentData.Completion result,
                                  MultipartFile pages, MultipartFile generatedFile, MultipartFile assetsFile,
                                  MultipartFile previewPdf) throws IOException {
        return complete(id, attempt, credential, result, pages, generatedFile, assetsFile, previewPdf, null);
    }

    /** 核对回报归属和尝试号，并将解析产物、标准 Markdown、预览 PDF、裁片或失败结果关联到当前任务。 */
    DocumentData.JobView complete(long id, int attempt, String credential, DocumentData.Completion result,
                                  MultipartFile pages, MultipartFile generatedFile, MultipartFile assetsFile,
                                  MultipartFile previewPdf, MultipartFile markdownFile) throws IOException {
        var current = repo.job(id, false);
        validateResultScope(current, attempt, credential, result);
        boolean hasMarkdown = markdownFile != null && !markdownFile.isEmpty();
        boolean hasPreviewPdf = previewPdf != null && !previewPdf.isEmpty();
        if ("INDEX".equals(current.type())) {
            if (pages != null || generatedFile != null || assetsFile != null || hasPreviewPdf || hasMarkdown) {
                throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_JOB_RESULT", "索引回报应使用 JSON。");
            }
            return completeIndex(current, attempt, credential, result);
        }
        if (result.indexCoverage() != null) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_JOB_RESULT", "解析任务不可提交索引报告。");
        }
        boolean succeeded = "SUCCEEDED".equals(result.outcome());
        String failure = result.errorCode();
        boolean convertingMd = "CONVERT_MD".equals(current.type());
        boolean generating = "RECHUNK".equals(current.type());
        if (succeeded) {
            boolean invalidParts = failure != null || (convertingMd
                    ? (pages != null || generatedFile != null || hasPreviewPdf || !hasMarkdown)
                    : (generating ? (pages != null || generatedFile == null || hasPreviewPdf || hasMarkdown)
                    : (pages == null || generatedFile != null || assetsFile != null || hasMarkdown)));
            if (invalidParts) {
                throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_JOB_RESULT", "任务回调结果部件不符合约定。");
            }
        } else if (!"FAILED".equals(result.outcome()) || pages != null || generatedFile != null || assetsFile != null
                || hasPreviewPdf || hasMarkdown || failure == null || !FAILURE_MESSAGES.containsKey(failure)) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_JOB_RESULT", "解析任务结果不符合约定。");
        }
        var generated = succeeded && generating ? decodeGenerated(current, generatedFile) : List.<ChunkData.Generated>of();
        var assetBatch = succeeded && (generating || convertingMd) && assetsFile != null && !assetsFile.isEmpty()
                ? decodeAndStoreAssets(current, assetsFile, convertingMd) : new StoredAssets(List.of(), List.of(), "");
        var stored = succeeded && !generating && !convertingMd ? files.saveParsed(files.decodePages(pages)) : null;
        var storedPreview = succeeded && !generating && !convertingMd && hasPreviewPdf ? files.savePreviewPdf(previewPdf) : null;
        var storedMarkdown = succeeded && convertingMd ? files.saveMarkdown(markdownFile) : null;
        String contentDigest;
        if (!succeeded) {
            contentDigest = failure;
        } else if (convertingMd) {
            contentDigest = storedMarkdown.digest() + "\n" + assetBatch.digest();
        } else if (generating) {
            contentDigest = DocumentFiles.digest((json.writeValueAsString(generated) + "\n" + assetBatch.digest()).getBytes(StandardCharsets.UTF_8));
        } else {
            contentDigest = stored.digest() + (storedPreview == null ? "" : "\n" + storedPreview.digest());
        }
        String digest = DocumentFiles.digest((result.outcome() + "\n" + contentDigest).getBytes(StandardCharsets.UTF_8));

        try {
            var completion = transactions.execute(status -> {
                repo.requireCourse(current.courseId(), true);
                var locked = repo.job(id, true);
                validateResultScope(locked, attempt, credential, result);
                if (locked.resultDigest() != null) {
                    if (!locked.resultDigest().equals(digest)) {
                        throw new DocumentError(HttpStatus.CONFLICT, "RESULT_CONFLICT", "本次解析尝试已记录不同结果。");
                    }
                    return new Outcome(DocumentRepository.view(locked), false);
                }
                validateActive(locked, attempt, credential);
                if (succeeded && convertingMd) {
                    int updated = repo.db.update("""
                            UPDATE document_version SET markdown_file_key = ?,
                              review_status = 'PENDING_REVIEW', index_status = 'NOT_READY',
                              updated_at = UTC_TIMESTAMP(3) WHERE id = ? AND course_id = ? AND revision = ?
                            """, storedMarkdown.key(), locked.versionId(), locked.courseId(), locked.expectedRevision());
                    if (updated != 1) throw DocumentError.stale();
                    chunks.persistAssets(locked, assetBatch.persisted());
                } else if (succeeded && generating) {
                    chunks.appendGenerated(locked, generated, assetBatch.persisted());
                } else if (succeeded) {
                    int updated = repo.db.update("""
                            UPDATE document_version SET parsed_file_key = ?,
                              preview_file_key = COALESCE(?, preview_file_key),
                              review_status = 'PENDING_REVIEW',
                              updated_at = UTC_TIMESTAMP(3) WHERE id = ? AND course_id = ? AND revision = ?
                            """, stored.key(), storedPreview == null ? null : storedPreview.key(),
                            locked.versionId(), locked.courseId(), locked.expectedRevision());
                    if (updated != 1) throw DocumentError.stale();
                }
                repo.db.update("""
                        UPDATE document_job SET status = ?, finished_at = UTC_TIMESTAMP(3), error_code = ?,
                          error_summary = ?, result_digest = ?, updated_at = UTC_TIMESTAMP(3) WHERE id = ?
                        """, result.outcome(), failure, failure == null ? null : FAILURE_MESSAGES.get(failure), digest, id);
                return new Outcome(DocumentRepository.view(repo.job(id, true)),
                        stored != null || storedPreview != null || storedMarkdown != null || !assetBatch.files().isEmpty());
            });
            if (!completion.useFile()) {
                if (stored != null) files.removeUnused(stored);
                if (storedPreview != null) files.removeUnused(storedPreview);
                if (storedMarkdown != null) files.removeUnused(storedMarkdown);
                assetBatch.files().forEach(files::removeUnused);
            }
            return completion.view();
        } catch (DocumentError error) {
            if (stored != null) files.removeUnused(stored);
            if (storedPreview != null) files.removeUnused(storedPreview);
            if (storedMarkdown != null) files.removeUnused(storedMarkdown);
            assetBatch.files().forEach(files::removeUnused);
            throw error;
        }
    }

    /** 承载本次回调已落盘的图片裁片及摘要，用于事务成功绑定或异常清理。 */
    private record StoredAssets(List<ChunkService.PersistedAsset> persisted, List<DocumentFiles.Stored> files, String digest) {}

    /** 解析并校验回调上传的图片资产列表，逐张核验魔数并写入受控目录。 */
    private StoredAssets decodeAndStoreAssets(DocumentRepository.Job job, MultipartFile payload, boolean docmindBatch) throws IOException {
        long maxBytes = docmindBatch ? 96L * 1024 * 1024 : 16L * 1024 * 1024;
        int maxCount = docmindBatch ? 800 : 60;
        if (payload.getSize() > maxBytes) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ASSET", "裁片回调载荷超出上限。");
        }
        DocumentData.AssetPayload[] items;
        try {
            items = json.readValue(payload.getBytes(), DocumentData.AssetPayload[].class);
        } catch (tools.jackson.core.JacksonException ex) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ASSET", "裁片元数据格式无效。");
        }
        if (items == null || items.length == 0) return new StoredAssets(List.of(), List.of(), "");
        if (items.length > maxCount) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ASSET", "单批回调裁片数量超出上限。");
        }
        var persisted = new java.util.ArrayList<ChunkService.PersistedAsset>();
        var storedFiles = new java.util.ArrayList<DocumentFiles.Stored>();
        var digestBuilder = new StringBuilder();
        var seen = new java.util.HashSet<String>();
        try {
            for (var item : items) {
                String type = item == null || item.assetType() == null ? "FIGURE" : item.assetType();
                String source = item == null || item.extractSource() == null ? "EMBEDDED" : item.extractSource();
                if (item == null || item.assetKey() == null || item.assetKey().isBlank() || item.assetKey().length() > 64
                        || !seen.add(item.assetKey())
                        || !Set.of("FIGURE", "TABLE_SNAP").contains(type)
                        || !Set.of("DOCMIND", "EMBEDDED", "VECTOR_CROP", "MANUAL").contains(source)
                        || item.pdfPage() < job.pageFrom() || item.pdfPage() > job.pageTo()
                        || item.imageBase64() == null || item.imageBase64().isBlank()) {
                    throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ASSET", "裁片页码、标识或来源类型不符合约定。");
                }
                byte[] bytes;
                try {
                    bytes = java.util.Base64.getDecoder().decode(item.imageBase64());
                } catch (IllegalArgumentException ex) {
                    throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ASSET", "裁片图片 Base64 编码无效。");
                }
                var stored = files.saveAsset(bytes);
                storedFiles.add(stored);
                String bboxJson = item.bbox() == null ? null : json.writeValueAsString(item.bbox());
                persisted.add(new ChunkService.PersistedAsset(
                        item.assetKey(), type, item.pdfPage(), bboxJson, stored.key(),
                        item.captionText() == null ? null : item.captionText().strip(), source));
                digestBuilder.append(item.assetKey()).append(':').append(stored.digest()).append('\n');
            }
            return new StoredAssets(persisted, storedFiles, DocumentFiles.digest(digestBuilder.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (DocumentError | IOException ex) {
            storedFiles.forEach(files::removeUnused);
            throw ex;
        }
    }

    /** 读取有界候选数组，并核对返回数据的任务页范围。 */
    private List<ChunkData.Generated> decodeGenerated(DocumentRepository.Job job, MultipartFile payload) throws IOException {
        long maxPayloadBytes = (job.markdownKey() != null && !job.markdownKey().isBlank()) ? 12L * 1024 * 1024 : 4L * 1024 * 1024;
        if (payload.isEmpty() || payload.getSize() > maxPayloadBytes) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_CHUNKS", "候选切片文件为空或超出上限。");
        }
        ChunkData.Generated[] values;
        try {
            values = json.readValue(payload.getBytes(), ChunkData.Generated[].class);
        } catch (tools.jackson.core.JacksonException ex) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_CHUNKS", "候选切片文件格式无效。");
        }
        if (values == null) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_CHUNKS", "候选切片文件为空。");
        }
        var result = java.util.Arrays.asList(values);
        chunks.verifyGenerated(job, result);
        return result;
    }

    /** 标记当前回调暂存的页文件是否被任务结果采用。 */
    private record Outcome(DocumentData.JobView view, boolean useFile) {}

    /** 在单机轮询中限制同时运行的解析任务，并为下一条记录写入租约。 */
    private DocumentRepository.Job claim() {
        var ids = repo.db.queryForList("""
                SELECT j.id FROM document_job j
                WHERE j.job_type IN ('PARSE', 'CONVERT_MD', 'RECHUNK', 'INDEX') AND j.status IN ('PENDING', 'QUEUED')
                  AND NOT EXISTS (SELECT 1 FROM document_job running
                        WHERE running.job_type IN ('PARSE', 'CONVERT_MD', 'RECHUNK', 'INDEX') AND running.status = 'RUNNING')
                ORDER BY j.id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, Long.class);
        if (ids.isEmpty()) return null;
        var job = repo.job(ids.get(0), true);
        if (!job.candidate() || job.revision() != job.expectedRevision()) {
            repo.db.update("""
                    UPDATE document_job SET status = 'FAILED', finished_at = UTC_TIMESTAMP(3),
                      error_code = 'STALE_JOB_ATTEMPT', error_summary = '此资料版本已变更。'
                    WHERE id = ?
                    """, job.id());
            return null;
        }
        var now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        int duration = "INDEX".equals(job.type()) ? indexLeaseSeconds
                : ("CONVERT_MD".equals(job.type()) ? Math.max(1800, Math.max(leaseSeconds, indexLeaseSeconds)) : leaseSeconds);
        repo.db.update("""
                UPDATE document_job SET status = 'RUNNING', claimed_at = ?, lease_expires_at = ?,
                  updated_at = UTC_TIMESTAMP(3) WHERE id = ?
                """, now, now.plusSeconds(duration), job.id());
        return repo.job(job.id(), true);
    }

    /** 释放全部租约已到期的运行中任务；索引任务状态与版本状态分离更新，防止版本变动造成槽位永久死锁。 */
    public void releaseExpiredJobs() {
        repo.db.update("""
                UPDATE document_job
                SET status = 'FAILED', finished_at = UTC_TIMESTAMP(3), error_code = 'LEASE_EXPIRED',
                    error_summary = '等待解析结果超时，可重试。', updated_at = UTC_TIMESTAMP(3)
                WHERE status = 'RUNNING' AND job_type IN ('PARSE', 'CONVERT_MD', 'RECHUNK') AND lease_expires_at <= UTC_TIMESTAMP(3)
                """);
        transactions.executeWithoutResult(status -> {
            repo.db.update("""
                    UPDATE document_version v
                    JOIN document_job j ON j.document_version_id = v.id AND j.course_id = v.course_id
                    SET v.index_status = 'FAILED'
                    WHERE j.status = 'RUNNING' AND j.job_type = 'INDEX' AND j.lease_expires_at <= UTC_TIMESTAMP(3)
                      AND v.revision = j.expected_revision AND v.index_status = 'BUILDING'
                    """);
            repo.db.update("""
                    UPDATE document_job
                    SET status = 'FAILED', finished_at = UTC_TIMESTAMP(3), error_code = 'LEASE_EXPIRED',
                        error_summary = '等待索引结果超时，可重试。', updated_at = UTC_TIMESTAMP(3)
                    WHERE status = 'RUNNING' AND job_type = 'INDEX' AND lease_expires_at <= UTC_TIMESTAMP(3)
                    """);
        });
    }

    /** 仅在本次尝试仍运行时登记派发失败，版本修订变更时仍确保释放全局任务槽位。 */
    private void failDispatch(DocumentRepository.Job job) {
        if ("INDEX".equals(job.type())) {
            transactions.executeWithoutResult(status -> {
                repo.db.update("""
                        UPDATE document_version v
                        JOIN document_job j ON j.document_version_id = v.id AND j.course_id = v.course_id
                        SET v.index_status = 'FAILED'
                        WHERE j.id = ? AND j.attempt_no = ? AND j.status = 'RUNNING'
                          AND v.revision = j.expected_revision AND v.index_status = 'BUILDING'
                        """, job.id(), job.attempt());
                repo.db.update("""
                        UPDATE document_job
                        SET status = 'FAILED', finished_at = UTC_TIMESTAMP(3), error_code = 'AI_UNAVAILABLE',
                            error_summary = '无法派发索引任务，可重试。', updated_at = UTC_TIMESTAMP(3)
                        WHERE id = ? AND attempt_no = ? AND status = 'RUNNING'
                        """, job.id(), job.attempt());
            });
            return;
        }
        repo.db.update("""
                UPDATE document_job SET status = 'FAILED', finished_at = UTC_TIMESTAMP(3),
                  error_code = 'AI_UNAVAILABLE', error_summary = '无法派发给 PDF 解析服务，可重试。',
                  updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND attempt_no = ? AND status = 'RUNNING'
                """, job.id(), job.attempt());
    }

    /** 拒绝已超期、已完成或版本状态不符的读写操作。 */
    private void validateActive(DocumentRepository.Job job, int attempt, String token) {
        validateLease(job, attempt, token, false);
        if (!"RUNNING".equals(job.status()) || job.expectedRevision() != job.revision()
                || !job.lease().isAfter(Instant.now())) throw DocumentError.stale();
    }

    /** 核对回报中的任务凭证、版本及修订号；已记录结果摘要时允许自动发布后的同尝试幂等重放。 */
    private void validateResultScope(DocumentRepository.Job job, int attempt, String token, DocumentData.Completion result) {
        validateLease(job, attempt, token, job.resultDigest() != null);
        if (!Long.toString(job.versionId()).equals(result.versionId()) || job.expectedRevision() != result.expectedRevision()) {
            throw DocumentError.stale();
        }
    }

    /** 将租约限制在指定任务、尝试、版本及修订号；幂等结果重放时允许版本已晋升为当前发布指针。 */
    private void validateLease(DocumentRepository.Job job, int attempt, String token, boolean allowRecordedReplay) {
        if (!Set.of("PARSE", "CONVERT_MD", "RECHUNK", "INDEX").contains(job.type()) || job.attempt() != attempt
                || (!job.candidate() && !allowRecordedReplay) || job.lease() == null) throw DocumentError.stale();
        if (token == null || token.length() != 64 || !MessageDigest.isEqual(
                token.getBytes(StandardCharsets.US_ASCII), leaseToken(job).getBytes(StandardCharsets.US_ASCII))) {
            throw new DocumentError(HttpStatus.FORBIDDEN, "JOB_LEASE_FORBIDDEN", "解析任务凭据无效。");
        }
    }

    /** 将内部任务记录转换为下发给 FastAPI 的最小清单，切片任务同步下发课程启用目录、文本与图片外发授权及 Markdown 就绪标记。 */
    private DocumentData.Dispatch dispatch(DocumentRepository.Job job) {
        var outline = "RECHUNK".equals(job.type()) ? repo.courseOutline(job.courseId()) : List.<DocumentData.OutlineChapter>of();
        String fmt = ("RECHUNK".equals(job.type()) || "CONVERT_MD".equals(job.type())) && job.previewKey() != null
                ? "PDF" : job.sourceFormat();
        boolean markdownReady = job.markdownKey() != null && !job.markdownKey().isBlank();
        return new DocumentData.Dispatch(Long.toString(job.id()), job.attempt(), Long.toString(job.courseId()),
                Long.toString(job.versionId()), job.type(), fmt, job.expectedRevision(), job.lease(),
                job.pageFrom(), job.pageTo(), job.skipBlankPages(), job.ingestPageFrom(), job.ingestPageTo(),
                job.externalTextProcessingAllowed(), job.externalImageProcessingAllowed(),
                markdownReady, outline);
    }

    /** 使用服务凭据派生仅用于当前解析尝试的 HMAC 租约。 */
    private String leaseToken(DocumentRepository.Job job) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(config.getAi().getOutboundToken().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String content = "document-job:" + job.id() + ":" + job.courseId() + ":" + job.versionId() + ":"
                    + job.attempt() + ":" + job.expectedRevision() + ":" + job.lease().toEpochMilli();
            return HexFormat.of().formatHex(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法签发资料任务租约", ex);
        }
    }
}
