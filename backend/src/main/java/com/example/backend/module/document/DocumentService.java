package com.example.backend.module.document;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 处理管理员的资料上传、查询、预览与重试。 */
@Service
class DocumentService {
    private final DocumentRepository repo;
    private final DocumentFiles files;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    /** 组合资料持久化、本地文件和事务依赖。 */
    DocumentService(DocumentRepository repo, DocumentFiles files, TransactionTemplate transactions, ObjectMapper json) {
        this.repo = repo;
        this.files = files;
        this.transactions = transactions;
        this.json = json;
    }

    /** 返回当前课程范围内的资料列表与每个资料的最新候选。 */
    DocumentData.Page<DocumentData.Entry> list(long courseId, Long chapterId, String keyword, String availability,
                                               int page, int size) {
        repo.requireCourse(courseId, false);
        requireChapter(courseId, chapterId, false);
        var matches = repo.list(courseId, chapterId, keyword, availability, page, size);
        if (matches.items().isEmpty()) {
            return new DocumentData.Page<>(List.of(), page, size, matches.total());
        }
        List<Long> versionIds = matches.items().stream().map(DocumentRepository.Version::id).toList();
        var summaries = repo.qualitySummaries(courseId, versionIds);
        var jobsByVer = repo.jobsByVersions(courseId, versionIds);
        var entries = matches.items().stream()
                .map(v -> entry(v, summaries.getOrDefault(v.id(), new DocumentData.QualitySummary(0, 0, 0, 0, 0)),
                        jobsByVer.getOrDefault(v.id(), Map.of())))
                .toList();
        return new DocumentData.Page<>(entries, page, size, matches.total());
    }

    private static final String STUDENT_DOCUMENTS = """
            FROM course_document d
            JOIN course c ON c.id=d.course_id
            JOIN document_version v ON v.course_id=d.course_id AND v.document_id=d.id AND v.id=d.current_version_id
            LEFT JOIN chapter ch ON ch.course_id=d.course_id AND ch.id=d.chapter_id
            WHERE d.course_id=? AND c.status='PUBLISHED' AND d.availability_status='ACTIVE'
              AND v.student_preview_allowed=1 AND v.review_status='APPROVED' AND v.index_status='READY'
            """;

    /** 列出已发布课程中当前被允许预览的资料。 */
    DocumentData.Page<DocumentData.StudentEntry> studentList(long course, Long chapter, Long versionId, int page, int size) {
        if (repo.db.queryForList("SELECT id FROM course WHERE id=? AND status='PUBLISHED'", Long.class, course).isEmpty()) {
            throw DocumentError.missing();
        }
        String filter = STUDENT_DOCUMENTS + " AND (? IS NULL OR d.chapter_id IS NULL OR d.chapter_id=?) AND (? IS NULL OR v.id=?)";
        var items = repo.db.query(
                "SELECT d.id AS document_id,v.id AS version_id,v.title,d.chapter_id,ch.title AS chapter_title,v.source_note,v.source_format,v.parsed_file_key "
                        + filter + " ORDER BY d.id LIMIT ? OFFSET ?",
                (rs, n) -> {
                    String fmt = rs.getString("source_format");
                    String sourceFormat = (fmt == null || fmt.isBlank()) ? "PDF" : fmt;
                    return new DocumentData.StudentEntry(rs.getString("document_id"), rs.getString("version_id"),
                            rs.getString("title"), rs.getString("chapter_id"), rs.getString("chapter_title"),
                            rs.getString("source_note"), sourceFormat, DocumentFiles.previewTypeOf(sourceFormat),
                            "PDF".equals(sourceFormat) ? files.printedPages(rs.getString("parsed_file_key")) : Map.of());
                },
                course, chapter, chapter, versionId, versionId, size, (page - 1L) * size);
        Long total = repo.db.queryForObject("SELECT COUNT(*) " + filter, Long.class, course, chapter, chapter, versionId, versionId);
        return new DocumentData.Page<>(items, page, size, Objects.requireNonNull(total));
    }

    /** 封装经过课程与版本授权核验的资料文件及响应媒体类型。 */
    record PreviewResource(org.springframework.core.io.FileSystemResource resource,
                           org.springframework.http.MediaType mediaType,
                           String filename,
                           String sourceFormat) {}

    /** 通过有效发布指针解析学生端网页内预览资源（Office 文档读取后台转码 PDF，其余读取原件）。 */
    PreviewResource studentPreview(long course, long document, long version) {
        var rows = repo.db.query(
                "SELECT v.original_file_key, v.preview_file_key, v.source_format, v.title " + STUDENT_DOCUMENTS + " AND d.id=? AND v.id=?",
                (rs, n) -> new String[]{
                        rs.getString("original_file_key"),
                        rs.getString("preview_file_key"),
                        rs.getString("source_format"),
                        rs.getString("title")
                },
                course, document, version);
        if (rows.isEmpty()) throw DocumentError.missing();
        var row = rows.get(0);
        return resolvePreviewResource(row[0], row[1], row[2], row[3]);
    }

    /** 在服务端校验课程与版本归属后返回管理端网页内预览资源（PPTX/DOCX 返回转码 PDF）。 */
    PreviewResource adminPreview(long courseId, long documentId, long versionId) {
        var ver = repo.version(courseId, documentId, versionId);
        return resolvePreviewResource(ver.originalKey(), ver.previewKey(), ver.sourceFormat(), ver.title());
    }

    /** 根据原件格式选择直接输出原件或输出已生成的预览 PDF。 */
    private PreviewResource resolvePreviewResource(String originalKey, String previewKey, String fmt, String title) {
        String sourceFormat = (fmt == null || fmt.isBlank()) ? "PDF" : fmt;
        boolean needsOfficePreview = "PPTX".equals(sourceFormat) || "DOCX".equals(sourceFormat);
        String key = needsOfficePreview ? previewKey : originalKey;
        if (needsOfficePreview && (key == null || key.isBlank())) {
            throw new DocumentError(HttpStatus.CONFLICT, "PREVIEW_NOT_READY",
                    "该 Office 资料尚未完成转码预览 PDF 生成，请等待解析任务完成或重试。");
        }
        String ext = key.contains(".") ? key.substring(key.lastIndexOf('.')) : ".pdf";
        String safeName = (title == null || title.isBlank() ? "document" : title.strip()) + ext;
        return new PreviewResource(files.original(key), DocumentFiles.mediaTypeForKey(key), safeName, sourceFormat);
    }

    /** 返回资料详情及版本历史，始终按课程查找。 */
    DocumentData.Detail detail(long courseId, long documentId) {
        var versions = repo.versions(courseId, documentId);
        if (versions.isEmpty()) throw DocumentError.missing();
        List<Long> versionIds = versions.stream().map(DocumentRepository.Version::id).toList();
        var summaries = repo.qualitySummaries(courseId, versionIds);
        var jobsByVer = repo.jobsByVersions(courseId, versionIds);
        var views = versions.stream()
                .map(v -> view(v, summaries.getOrDefault(v.id(), new DocumentData.QualitySummary(0, 0, 0, 0, 0)),
                        jobsByVer.getOrDefault(v.id(), Map.of())))
                .toList();
        var latest = versions.get(0);
        return new DocumentData.Detail(entry(latest, views.get(0)), views);
    }

    /** 修改资料在课程下的展示归属章节（null 表示整门课程），仅记录审计且不覆写既有切片归属。 */
    DocumentData.Entry updateChapter(long courseId, long documentId, long actor, String trace,
                                     DocumentData.UpdateChapter input) {
        Long nextChapterId = input == null ? null : input.chapterId();
        transactions.executeWithoutResult(status -> {
            repo.requireCourse(courseId, true);
            if (repo.versions(courseId, documentId).isEmpty()) throw DocumentError.missing();
            requireChapter(courseId, nextChapterId, true);
            int updated = repo.db.update("""
                    UPDATE course_document
                    SET chapter_id = ?, updated_at = UTC_TIMESTAMP(3)
                    WHERE course_id = ? AND id = ?
                    """, nextChapterId, courseId, documentId);
            if (updated != 1) throw DocumentError.missing();
            repo.audit(actor, courseId, "DOCUMENT_UPDATE_CHAPTER", "DOCUMENT", documentId, trace);
        });
        return detail(courseId, documentId).document();
    }

    /** 读取指定解析任务，并检查它确实属于路径中的课程。 */
    DocumentData.JobView job(long courseId, long jobId) {
        return DocumentRepository.view(requireJob(courseId, jobId, false));
    }

    /** 返回独立资料版本及相关解析状态。 */
    DocumentData.VersionView version(long courseId, long documentId, long versionId) {
        return view(repo.version(courseId, documentId, versionId));
    }

    /** 在服务端校验课程、资料与版本归属后返回管理端资料图片资产。 */
    AssetResource adminAsset(long courseId, long documentId, long versionId, long assetId) {
        String key = repo.adminAssetFileKey(courseId, documentId, versionId, assetId);
        return new AssetResource(files.asset(key), DocumentFiles.assetMediaType(key));
    }

    /** 在服务端核对课程发布、当前正式版本与学生预览授权后返回资料图片资产。 */
    AssetResource studentAsset(long courseId, long assetId) {
        String key = repo.studentAssetFileKey(courseId, assetId);
        return new AssetResource(files.asset(key), DocumentFiles.assetMediaType(key));
    }

    /** 封装经过权限校验的图片资源及其媒体类型。 */
    record AssetResource(org.springframework.core.io.FileSystemResource resource, org.springframework.http.MediaType mediaType) {}

    /** 在服务端校验课程与版本归属后返回原始上传文件。 */
    PreviewResource original(long courseId, long documentId, long versionId) {
        var ver = repo.version(courseId, documentId, versionId);
        String key = ver.originalKey();
        String ext = key.contains(".") ? key.substring(key.lastIndexOf('.')) : ".pdf";
        String safeName = (ver.title() == null || ver.title().isBlank() ? "document" : ver.title().strip()) + ext;
        return new PreviewResource(files.original(key), DocumentFiles.mediaTypeForKey(key), safeName, ver.sourceFormat());
    }

    /** 从已登记的解析产物读取按页预览内容。 */
    List<DocumentData.ParsedPage> parsedPages(long courseId, long documentId, long versionId) throws IOException {
        return files.readPages(repo.version(courseId, documentId, versionId).parsedKey());
    }

    /** 暂存原件后创建资料、版本、解析任务及对应的幂等回执。 */
    DocumentData.UploadResult upload(long courseId, long actor, String trace, String key, DocumentData.Upload input,
                                     MultipartFile pdf) throws IOException {
        validateIngestRange(input.ingestPageFrom(), input.ingestPageTo());
        var metadata = new DocumentData.Upload(input.title().strip(), input.chapterId(), input.sourceNote().strip(),
                input.licenseNote().strip(), input.allowedScope(), input.ingestPageFrom(), input.ingestPageTo());
        repo.requireCourse(courseId, false);
        var stored = files.saveOriginal(pdf);
        DocumentFiles.Stored storedMd = "MD".equals(stored.sourceFormat()) ? files.copyOriginalAsMarkdown(stored.key()) : null;
        String digest = digest(stored.digest() + "\n" + json.writeValueAsString(metadata));
        String scope = "course:" + courseId;
        try {
            var saved = Objects.requireNonNull(transactions.execute(status -> {
                repo.requireCourse(courseId, true);
                var prior = receipt(actor, scope, "DOCUMENT_UPLOAD", key, digest, DocumentData.UploadResult.class);
                if (prior != null) return new UploadWrite(prior, false);
                requireChapter(courseId, metadata.chapterId(), true);
                long docId = repo.insert("""
                        INSERT INTO course_document(course_id, chapter_id, created_at, updated_at)
                        VALUES (?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                        """, courseId, metadata.chapterId());
                var auth = metadata.allowedScope();
                long versionId = repo.insert("""
                        INSERT INTO document_version(course_id, document_id, version_no, title, original_file_key, source_format,
                          markdown_file_key, ingest_page_from, ingest_page_to, source_note, license_note, local_demo_use, student_preview_allowed,
                          external_text_processing_allowed, external_image_processing_allowed, review_status,
                          index_status, created_at, updated_at)
                        VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', 'NOT_READY', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                        """, courseId, docId, metadata.title(), stored.key(), stored.sourceFormat(),
                        storedMd == null ? null : storedMd.key(),
                        metadata.ingestPageFrom(), metadata.ingestPageTo(),
                        metadata.sourceNote(), metadata.licenseNote(),
                        auth.localDemoUse(), auth.studentPreviewAllowed(), auth.externalTextProcessingAllowed(),
                        auth.externalImageProcessingAllowed());
                long jobId = repo.insert("""
                        INSERT INTO document_job(course_id, document_version_id, job_type, status, created_at, updated_at)
                        VALUES (?, ?, 'PARSE', 'QUEUED', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                        """, courseId, versionId);
                var result = new DocumentData.UploadResult(Long.toString(docId), Long.toString(versionId),
                        DocumentRepository.view(repo.job(jobId, false)));
                repo.recordReceipt(actor, scope, "DOCUMENT_UPLOAD", digest(key), digest, result.documentId(),
                        json.writeValueAsString(result));
                repo.audit(actor, courseId, "DOCUMENT_UPLOAD", "DOCUMENT", docId, trace);
                return new UploadWrite(result, true);
            }));
            if (!saved.usedFile()) {
                files.removeUnused(stored);
                files.removeUnused(storedMd);
            }
            return saved.result();
        } catch (RuntimeException | Error ex) {
            files.removeUnused(stored);
            files.removeUnused(storedMd);
            throw ex;
        }
    }

    /** 为既有资料创建新候选版本（换原件、重解析、重切分或重建索引），不改变原正式发布版本指针。 */
    DocumentData.VersionCreation createVersion(long courseId, long documentId, long actor, String trace, String key,
                                               DocumentData.CreateVersion input, MultipartFile pdf) throws IOException {
        String mode = input.mode().strip();
        if (!java.util.Set.of("REPLACE_FILE", "REPARSE", "RECHUNK", "REINDEX").contains(mode)) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED",
                    "创建候选版本的模式必须为 REPLACE_FILE、REPARSE、RECHUNK 或 REINDEX。");
        }
        boolean replacing = "REPLACE_FILE".equals(mode);
        boolean hasFile = pdf != null && !pdf.isEmpty();
        if (replacing && !hasFile) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PDF", "更换原件时请上传非空资料文件。");
        }
        if (!replacing && hasFile) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "非换原件模式无需上传文件。");
        }
        if (!replacing && input.baseVersionId() == null) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "复用原件或切片时请指定 baseVersionId。");
        }
        validateIngestRange(input.ingestPageFrom(), input.ingestPageTo());
        repo.requireCourse(courseId, false);
        DocumentFiles.StoredOriginal stored = replacing ? files.saveOriginal(pdf) : null;
        var normalized = new DocumentData.CreateVersion(mode, input.baseVersionId(),
                trimOrNull(input.title()), trimOrNull(input.sourceNote()), trimOrNull(input.licenseNote()),
                input.allowedScope(), input.pdfPageFrom(), input.pdfPageTo(),
                input.ingestPageFrom(), input.ingestPageTo());
        String digest = digest((stored == null ? "" : stored.digest()) + "\n" + json.writeValueAsString(normalized));
        String scope = "document:" + documentId;
        try {
            var saved = Objects.requireNonNull(transactions.execute(status -> {
                repo.requireCourse(courseId, true);
                var versions = repo.versions(courseId, documentId);
                if (versions.isEmpty()) throw DocumentError.missing();
                var latest = versions.get(0);
                if (!"ACTIVE".equals(latest.availability())) {
                    throw new DocumentError(HttpStatus.CONFLICT, "DOCUMENT_DISABLED", "已停用的资料无法创建新版本。");
                }
                var prior = receipt(actor, scope, "DOCUMENT_VERSION_CREATE", key, digest, DocumentData.VersionCreation.class);
                if (prior != null) return new VersionWrite(prior, false);
                if (hasActiveJob(courseId, latest.id())) {
                    throw new DocumentError(HttpStatus.CONFLICT, "DOCUMENT_BUSY", "当前候选仍有后台任务执行中，请等待完成。");
                }
                var base = normalized.baseVersionId() == null ? latest : repo.version(courseId, documentId, normalized.baseVersionId());
                String title = requireNonBlankField(normalized.title(), base.title(), "资料标题不能为空。");
                String sourceNote = requireNonBlankField(normalized.sourceNote(), base.sourceNote(), "资料来源说明不能为空。");
                String licenseNote = requireNonBlankField(normalized.licenseNote(), base.licenseNote(), "资料授权说明不能为空。");
                var auth = normalized.allowedScope() != null ? normalized.allowedScope() : base.scope();
                int nextVersionNo = latest.versionNo() + 1;

                String originalKey = replacing ? stored.key() : base.originalKey();
                String sourceFormat = replacing ? stored.sourceFormat() : base.sourceFormat();
                if (!replacing) files.original(originalKey);
                String parsedKey = ("RECHUNK".equals(mode) || "REINDEX".equals(mode)) ? base.parsedKey() : null;
                String previewKey = ("RECHUNK".equals(mode) || "REINDEX".equals(mode)) ? base.previewKey() : null;
                String markdownKey = ("RECHUNK".equals(mode) || "REINDEX".equals(mode)) ? base.markdownKey() : null;
                Integer pageFrom = null;
                Integer pageTo = null;
                Integer ingestFrom = normalized.ingestPageFrom() != null ? normalized.ingestPageFrom() : base.ingestPageFrom();
                Integer ingestTo = normalized.ingestPageTo() != null ? normalized.ingestPageTo() : base.ingestPageTo();
                if ("RECHUNK".equals(mode)) {
                    var pages = readBasePages(base.parsedKey());
                    if (markdownKey != null && !markdownKey.isBlank()) {
                        pageFrom = normalized.pdfPageFrom() != null ? normalized.pdfPageFrom() : (ingestFrom != null ? ingestFrom : 1);
                        pageTo = normalized.pdfPageTo() != null ? normalized.pdfPageTo() : (ingestTo != null ? ingestTo : pages.size());
                        if (pageFrom < 1 || pageFrom > pageTo || pageTo > pages.size()) {
                            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED",
                                    "请提供合法的重切分起止页码，不能超出已解析页范围。");
                        }
                    } else {
                        int[] range = resolveRechunkRange(normalized.pdfPageFrom(), normalized.pdfPageTo(), pages.size());
                        pageFrom = range[0];
                        pageTo = range[1];
                    }
                } else if ("REINDEX".equals(mode)) {
                    readBasePages(base.parsedKey());
                }

                String reviewStatus = ("RECHUNK".equals(mode) || "REINDEX".equals(mode)) ? "PENDING_REVIEW" : "DRAFT";
                long versionId = repo.insert("""
                        INSERT INTO document_version(course_id, document_id, version_no, title, original_file_key, source_format,
                          parsed_file_key, preview_file_key, markdown_file_key, ingest_page_from, ingest_page_to, source_note, license_note, local_demo_use, student_preview_allowed,
                          external_text_processing_allowed, external_image_processing_allowed, review_status,
                          index_status, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'NOT_READY', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                        """, courseId, documentId, nextVersionNo, title, originalKey, sourceFormat, parsedKey, previewKey, markdownKey, ingestFrom, ingestTo, sourceNote,
                        licenseNote, auth.localDemoUse(), auth.studentPreviewAllowed(),
                        auth.externalTextProcessingAllowed(), auth.externalImageProcessingAllowed(), reviewStatus);

                DocumentData.VersionCreation creation;
                if ("REINDEX".equals(mode)) {
                    // 先复制基准版本的图示裁片资产，建立旧资产 ID 到新资产 ID 的映射
                    var assetMap = new java.util.LinkedHashMap<Long, Long>();
                    repo.db.query("""
                            SELECT id, asset_key, asset_type, pdf_page, CAST(bbox_json AS CHAR) AS bbox_json,
                              file_key, caption_text, extract_source
                            FROM document_asset WHERE course_id = ? AND document_version_id = ? ORDER BY id
                            """, rs -> {
                        long oldId = rs.getLong("id");
                        long newId = repo.insert("""
                                INSERT INTO document_asset(course_id, document_version_id, asset_key, asset_type,
                                  pdf_page, bbox_json, file_key, caption_text, extract_source, created_at)
                                VALUES (?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?, ?, UTC_TIMESTAMP(3))
                                """, courseId, versionId, rs.getString("asset_key"), rs.getString("asset_type"),
                                rs.getInt("pdf_page"), rs.getString("bbox_json"), rs.getString("file_key"),
                                rs.getString("caption_text"), rs.getString("extract_source"));
                        assetMap.put(oldId, newId);
                    }, courseId, base.id());
                    int copied = repo.db.update("""
                            INSERT INTO knowledge_chunk(course_id, document_version_id, chapter_id, knowledge_point_id,
                              asset_id, chunk_no, title, kind, origin_key, revision, content, pdf_page_from, pdf_page_to,
                              printed_page_label, quality_status, quality_flags_json, auto_classified,
                              review_status, review_note, is_enabled, created_at, updated_at)
                            SELECT k.course_id, ?, k.chapter_id, k.knowledge_point_id, na.id, k.chunk_no, k.title, k.kind,
                              k.origin_key, 1, k.content, k.pdf_page_from, k.pdf_page_to, k.printed_page_label,
                              k.quality_status, k.quality_flags_json, k.auto_classified,
                              'PENDING_REVIEW', NULL, 1, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)
                            FROM knowledge_chunk k
                            LEFT JOIN document_asset oa ON oa.id = k.asset_id AND oa.course_id = k.course_id AND oa.document_version_id = k.document_version_id
                            LEFT JOIN document_asset na ON na.course_id = k.course_id AND na.document_version_id = ? AND na.asset_key = oa.asset_key
                            WHERE k.course_id = ? AND k.document_version_id = ? AND k.is_enabled = 1
                            ORDER BY k.chunk_no
                            """, versionId, versionId, courseId, base.id());
                    if (copied == 0) {
                        throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED",
                                "基准版本没有可复用的启用切片，无法执行重建索引。");
                    }
                    creation = new DocumentData.VersionCreation(false, null, version(courseId, documentId, versionId));
                } else {
                    String jobType = "RECHUNK".equals(mode) ? "RECHUNK" : "PARSE";
                    long jobId = repo.insert("""
                            INSERT INTO document_job(course_id, document_version_id, job_type, status,
                              pdf_page_from, pdf_page_to, created_at, updated_at)
                            VALUES (?, ?, ?, 'QUEUED', ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                            """, courseId, versionId, jobType, pageFrom, pageTo);
                    var jobResult = new DocumentData.UploadResult(Long.toString(documentId), Long.toString(versionId),
                            DocumentRepository.view(repo.job(jobId, false)));
                    creation = new DocumentData.VersionCreation(true, jobResult, null);
                }
                repo.recordReceipt(actor, scope, "DOCUMENT_VERSION_CREATE", digest(key), digest, Long.toString(versionId),
                        json.writeValueAsString(creation));
                repo.audit(actor, courseId, "DOCUMENT_VERSION_" + mode, "DOCUMENT_VERSION", versionId, trace);
                return new VersionWrite(creation, replacing);
            }));
            if (stored != null && !saved.usedFile()) files.removeUnused(stored);
            return saved.result();
        } catch (RuntimeException | Error ex) {
            if (stored != null) files.removeUnused(stored);
            throw ex;
        }
    }

    /** 判断重试请求是否已处理，再为可恢复失败分配新的尝试号。 */
    DocumentData.JobView retry(long courseId, long jobId, int expected, long actor, String trace, String key) {
        String scope = "document-job:" + jobId;
        String payload = digest(Integer.toString(expected));
        return transactions.execute(status -> {
            repo.requireCourse(courseId, true);
            var current = requireJob(courseId, jobId, true);
            var prior = receipt(actor, scope, "DOCUMENT_RETRY", key, payload, DocumentData.JobView.class);
            if (prior != null) return prior;

            if (!current.candidate()) throw DocumentError.stale();
            DocumentData.JobView view = DocumentRepository.view(current);
            if (current.attempt() == expected + 1
                    && ("QUEUED".equals(view.status()) || "RUNNING".equals(view.status()))) {
                repo.recordReceipt(actor, scope, "DOCUMENT_RETRY", digest(key), payload, view.jobId(),
                        json.writeValueAsString(view));
                return view;
            }
            if (current.attempt() != expected || !view.retryable()) {
                throw new DocumentError(HttpStatus.CONFLICT, "JOB_NOT_RETRYABLE", "此尝试已变化或失败原因不可重试。");
            }
            if ("INDEX".equals(current.type())) {
                if (current.expectedRevision() != current.revision()) throw DocumentError.stale();
                repo.db.update("UPDATE document_version SET index_status='BUILDING' WHERE id=?", current.versionId());
            } else {
                files.original(current.originalKey());
            }
            repo.db.update("""
                    UPDATE document_job SET status = 'QUEUED', attempt_no = attempt_no + 1, expected_revision = ?,
                      lease_expires_at = NULL, claimed_at = NULL, finished_at = NULL, error_code = NULL,
                      error_summary = NULL, result_digest = NULL, updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ?
                    """, current.revision(), jobId);
            var updated = DocumentRepository.view(repo.job(jobId, true));
            repo.recordReceipt(actor, scope, "DOCUMENT_RETRY", digest(key), payload, updated.jobId(),
                    json.writeValueAsString(updated));
            repo.audit(actor, courseId, "DOCUMENT_RETRY", "DOCUMENT_JOB", jobId, trace);
            return updated;
        });
    }

    /** 上传回执同时标记本请求暂存的原件是否已使用。 */
    private record UploadWrite(DocumentData.UploadResult result, boolean usedFile) {}

    /** 新建版本回执同时标记新上传原件是否被事务采用。 */
    private record VersionWrite(DocumentData.VersionCreation result, boolean usedFile) {}

    /** 提交将资料目标有效页转为标准化图文 Markdown 的异步后台任务（CONVERT_MD）。 */
    DocumentData.JobView queueMarkdownConvert(long courseId, long documentId, long versionId,
                                              DocumentData.MarkdownConvertRequest input, String key,
                                              long actor, String trace) throws IOException {
        var source = repo.version(courseId, documentId, versionId);
        var pages = readBasePages(source.parsedKey());
        String fmt = source.sourceFormat() == null || source.sourceFormat().isBlank() ? "PDF" : source.sourceFormat();
        if (!"MD".equals(fmt) && !"TXT".equals(fmt) && !source.scope().externalTextProcessingAllowed()) {
            throw new DocumentError(HttpStatus.CONFLICT, "EXTERNAL_TEXT_NOT_ALLOWED",
                    "当前版本未开启第三方文本处理授权，无法调用阿里云 DocMind 转换标准 Markdown。");
        }
        int from = input.pdfPageFrom() != null ? input.pdfPageFrom() : (source.ingestPageFrom() != null ? source.ingestPageFrom() : 1);
        int to = input.pdfPageTo() != null ? input.pdfPageTo() : (source.ingestPageTo() != null ? source.ingestPageTo() : pages.size());
        if (from < 1 || from > to || to > pages.size()) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED",
                    "转换标准 Markdown 的页范围无效，须位于 1 至 " + pages.size() + " 页之间。");
        }
        boolean skipBlankPages = input.skipBlankPages() == null || input.skipBlankPages();
        String scope = "markdown-version:" + versionId;
        String digest = digest(json.writeValueAsString(Map.of(
                "from", from, "to", to,
                "skipBlankPages", skipBlankPages,
                "expectedRevision", input.expectedRevision())));
        return transactions.execute(status -> {
            repo.requireCourse(courseId, true);
            var latest = repo.versions(courseId, documentId).stream().findFirst().orElseThrow(DocumentError::missing);
            if (latest.id() != versionId || !"ACTIVE".equals(latest.availability())
                    || latest.parsedKey() == null || Objects.equals(latest.currentVersionId(), versionId)
                    || java.util.Set.of("BUILDING", "READY").contains(latest.indexStatus())) {
                throw new DocumentError(HttpStatus.CONFLICT, "VERSION_NOT_EDITABLE", "请选择已解析且尚未发布或建立索引的最新候选版本。");
            }
            var prior = receipt(actor, scope, "DOCUMENT_CONVERT_MD", key, digest, DocumentData.JobView.class);
            if (prior != null) return prior;
            if (latest.revision() != input.expectedRevision()) {
                throw new DocumentError(HttpStatus.CONFLICT, "VERSION_CONFLICT", "资料版本修订号已变更，请刷新后再试。");
            }
            var existing = repo.markdownJob(courseId, versionId);
            if (hasActiveJob(courseId, versionId)) {
                boolean sameActiveMd = existing != null
                        && java.util.Set.of("PENDING", "QUEUED", "RUNNING").contains(existing.status())
                        && Objects.equals(existing.pageFrom(), from) && Objects.equals(existing.pageTo(), to)
                        && existing.skipBlankPages() == skipBlankPages;
                if (sameActiveMd) {
                    var activeView = DocumentRepository.view(existing);
                    repo.recordReceipt(actor, scope, "DOCUMENT_CONVERT_MD", digest(key), digest, activeView.jobId(),
                            json.writeValueAsString(activeView));
                    return activeView;
                }
                throw new DocumentError(HttpStatus.CONFLICT, "DOCUMENT_BUSY", "当前候选仍有后台任务执行中，请等待完成。");
            }
            long jobId;
            if (existing == null) {
                jobId = repo.insert("""
                        INSERT INTO document_job(course_id, document_version_id, job_type, status,
                          expected_revision, pdf_page_from, pdf_page_to, skip_blank_pages, created_at, updated_at)
                        VALUES (?, ?, 'CONVERT_MD', 'QUEUED', ?, ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                        """, courseId, versionId, latest.revision(), from, to, skipBlankPages);
            } else {
                jobId = existing.id();
                repo.db.update("""
                        UPDATE document_job SET status = 'QUEUED', attempt_no = attempt_no + 1, expected_revision = ?,
                          pdf_page_from = ?, pdf_page_to = ?, skip_blank_pages = ?, lease_expires_at = NULL, claimed_at = NULL,
                          finished_at = NULL, error_code = NULL, error_summary = NULL, result_digest = NULL,
                          updated_at = UTC_TIMESTAMP(3)
                        WHERE id = ?
                        """, latest.revision(), from, to, skipBlankPages, jobId);
            }
            var result = DocumentRepository.view(repo.job(jobId, true));
            repo.recordReceipt(actor, scope, "DOCUMENT_CONVERT_MD", digest(key), digest, result.jobId(),
                    json.writeValueAsString(result));
            repo.audit(actor, courseId, "DOCUMENT_CONVERT_MD", "DOCUMENT_JOB", jobId, trace);
            return result;
        });
    }

    /** 读取指定版本的标准 Markdown 审校文稿与关联图片资产列表。 */
    DocumentData.MarkdownView getMarkdown(long courseId, long documentId, long versionId) throws IOException {
        var ver = repo.version(courseId, documentId, versionId);
        int totalPages = ver.parsedKey() == null ? 0 : files.readPages(ver.parsedKey()).size();
        boolean ready = ver.markdownKey() != null && !ver.markdownKey().isBlank();
        String content = ready ? files.readMarkdown(ver.markdownKey()) : "";
        var assets = repo.versionAssets(courseId, versionId);
        return new DocumentData.MarkdownView(Long.toString(ver.documentId()), Long.toString(ver.id()),
                ver.revision(), ready, content, ver.ingestPageFrom(), ver.ingestPageTo(), totalPages,
                assets, ver.updatedAt());
    }

    /** 保存管理员在审校台微调或删减冗余插图后的标准 Markdown 文稿，并递增版本修订号。 */
    DocumentData.MarkdownView saveMarkdown(long courseId, long documentId, long versionId,
                                           DocumentData.MarkdownUpdateRequest input,
                                           long actor, String trace) throws IOException {
        var stored = files.saveMarkdown(input.content());
        try {
            transactions.executeWithoutResult(status -> {
                repo.requireCourse(courseId, true);
                var latest = repo.versions(courseId, documentId).stream().findFirst().orElseThrow(DocumentError::missing);
                if (latest.id() != versionId || !"ACTIVE".equals(latest.availability())
                        || Objects.equals(latest.currentVersionId(), versionId)
                        || java.util.Set.of("BUILDING", "READY").contains(latest.indexStatus())) {
                    throw new DocumentError(HttpStatus.CONFLICT, "VERSION_NOT_EDITABLE", "请选择尚未发布或建立索引的最新候选版本。");
                }
                if (hasActiveJob(courseId, versionId)) {
                    throw new DocumentError(HttpStatus.CONFLICT, "DOCUMENT_BUSY", "当前版本仍有后台任务运行中，请稍后再保存。");
                }
                if (latest.revision() != input.expectedRevision()) {
                    throw new DocumentError(HttpStatus.CONFLICT, "VERSION_CONFLICT", "资料版本修订号已变更，请刷新后再保存。");
                }
                int updated = repo.db.update("""
                        UPDATE document_version SET markdown_file_key = ?, revision = revision + 1,
                          review_status = 'PENDING_REVIEW', index_status = 'NOT_READY', updated_at = UTC_TIMESTAMP(3)
                        WHERE id = ? AND course_id = ? AND revision = ?
                        """, stored.key(), versionId, courseId, input.expectedRevision());
                if (updated != 1) throw DocumentError.stale();
                repo.audit(actor, courseId, "DOCUMENT_MARKDOWN_EDIT", "DOCUMENT_VERSION", versionId, trace);
            });
            return getMarkdown(courseId, documentId, versionId);
        } catch (RuntimeException | Error ex) {
            files.removeUnused(stored);
            throw ex;
        }
    }

    /** 检查指定版本是否仍存在排队或运行中的后台任务。 */
    private boolean hasActiveJob(long courseId, long versionId) {
        return java.util.List.of(
                java.util.Optional.ofNullable(repo.parseJob(courseId, versionId)),
                java.util.Optional.ofNullable(repo.markdownJob(courseId, versionId)),
                java.util.Optional.ofNullable(repo.chunkJob(courseId, versionId)),
                java.util.Optional.ofNullable(repo.indexJob(courseId, versionId))
        ).stream().flatMap(java.util.Optional::stream)
                .anyMatch(job -> java.util.Set.of("PENDING", "QUEUED", "RUNNING").contains(job.status()));
    }

    /** 读取基准版本的已解析页列表，未解析时拒绝复用。 */
    private List<DocumentData.ParsedPage> readBasePages(String parsedKey) {
        try {
            return files.readPages(parsedKey);
        } catch (IOException ex) {
            throw new DocumentError(HttpStatus.CONFLICT, "DOCUMENT_NOT_PARSED", "基准版本尚未完成解析，无法复用解析产物。");
        }
    }

    /** 校验重切分模式的页码范围，并在页数不超过单批上限时提供默认全范围。 */
    private static int[] resolveRechunkRange(Integer from, Integer to, int totalPages) {
        if (from == null && to == null) {
            if (totalPages > ChunkData.MAX_BATCH_PAGES) {
                throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED",
                        "基准版本超过 " + ChunkData.MAX_BATCH_PAGES + " 页，重切分时请指定起止页码。");
            }
            return new int[]{1, totalPages};
        }
        if (from == null || to == null || from < 1 || from > to || to > totalPages
                || to - from + 1 > ChunkData.MAX_BATCH_PAGES) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED",
                    "请提供合法的重切分起止页码，单批最多 " + ChunkData.MAX_BATCH_PAGES + " 页。");
        }
        return new int[]{from, to};
    }

    /** 去除可选字段首尾空白，保留省略状态为 null。 */
    private static String trimOrNull(String value) {
        return value == null ? null : value.strip();
    }

    /** 使用传入值覆盖基准值，但拒绝将必填元数据改为空白。 */
    private static String requireNonBlankField(String candidate, String fallback, String errorMessage) {
        if (candidate == null) return fallback;
        if (candidate.isBlank()) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", errorMessage);
        }
        return candidate;
    }

    /** 核对可选章节是否属于指定课程，上传时要求章节处于启用状态。 */
    private void requireChapter(long courseId, Long chapterId, boolean active) {
        if (chapterId == null) return;
        var rows = repo.db.queryForList("SELECT id FROM chapter WHERE course_id = ? AND id = ?"
                + (active ? " AND status = 'ACTIVE'" : ""), Long.class, courseId, chapterId);
        if (rows.isEmpty()) throw DocumentError.missing();
    }

    /** 检查指定任务属于当前课程的解析、转 Markdown 或切分流程。 */
    private DocumentRepository.Job requireJob(long courseId, long jobId, boolean lock) {
        var current = repo.job(jobId, lock);
        if (current.courseId() != courseId || !java.util.Set.of("PARSE", "CONVERT_MD", "RECHUNK", "INDEX").contains(current.type())) {
            throw DocumentError.missing();
        }
        return current;
    }

    /** 对同一幂等键核对请求摘要并返回首次成功响应。 */
    private <T> T receipt(long actor, String scope, String action, String key, String digest, Class<T> type) {
        var prior = repo.receipt(actor, scope, action, digest(key));
        if (prior == null) return null;
        if (!digest.equals(prior.digest())) {
            throw new DocumentError(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "同一幂等键已用于不同资料请求。");
        }
        return json.readValue(prior.response(), type);
    }

    /** 将数据库资料可用标记、发布版本指针与预加载的候选版本视图转换成列表条目。 */
    private DocumentData.Entry entry(DocumentRepository.Version version, DocumentData.QualitySummary summary,
                                     Map<String, DocumentRepository.Job> jobs) {
        return entry(version, view(version, summary, jobs));
    }

    /** 将数据库资料可用标记和候选版本视图转换成对外资料条目。 */
    private DocumentData.Entry entry(DocumentRepository.Version version, DocumentData.VersionView candidateView) {
        String availability = !"ACTIVE".equals(version.availability()) ? "DISABLED"
                : version.currentVersionId() == null ? "UNPUBLISHED" : "PUBLISHED";
        return new DocumentData.Entry(Long.toString(version.documentId()), Long.toString(version.courseId()),
                id(version.chapterId()), version.chapterTitle(), availability, id(version.currentVersionId()), candidateView);
    }

    /** 校验可选的知识库入库页码范围，须成对填写且位于 PDF 物理页上限内。 */
    private static void validateIngestRange(Integer from, Integer to) {
        if (from == null && to == null) return;
        if (from == null || to == null || from < 1 || from > to || to > DocumentFiles.MAX_PAGES) {
            throw new DocumentError(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED",
                    "知识库入库页码范围须同时填写起止页，且在 1 至 " + DocumentFiles.MAX_PAGES + " 页之间。");
        }
    }

    /** 单版本查询入口：组装版本响应和关联任务。 */
    private DocumentData.VersionView view(DocumentRepository.Version version) {
        var summary = repo.qualitySummary(version.courseId(), version.id());
        var jobs = repo.jobsByVersions(version.courseId(), List.of(version.id()))
                .getOrDefault(version.id(), Map.of());
        return view(version, summary, jobs);
    }

    /** 使用预加载的质量汇总与任务映射组装版本响应，不输出本地文件路径。 */
    private DocumentData.VersionView view(DocumentRepository.Version version, DocumentData.QualitySummary summary,
                                          Map<String, DocumentRepository.Job> jobs) {
        String fmt = version.sourceFormat() == null || version.sourceFormat().isBlank() ? "PDF" : version.sourceFormat();
        boolean previewReady = !("PPTX".equals(fmt) || "DOCX".equals(fmt)) || version.previewKey() != null;
        return new DocumentData.VersionView(Long.toString(version.documentId()), Long.toString(version.id()),
                version.versionNo(), version.title(), id(version.chapterId()), version.sourceNote(), version.licenseNote(),
                version.scope(), "PENDING_PARSE".equals(version.reviewStatus()) ? "DRAFT" : version.reviewStatus(),
                "NOT_INDEXED".equals(version.indexStatus()) ? "NOT_READY" : version.indexStatus(), version.revision(),
                version.ingestPageFrom(), version.ingestPageTo(), version.autoPublishOnIndexReady(),
                summary,
                DocumentRepository.view(jobs.get("PARSE")),
                DocumentRepository.view(jobs.get("CONVERT_MD")),
                DocumentRepository.view(jobs.get("RECHUNK")),
                DocumentRepository.view(jobs.get("INDEX")),
                Objects.equals(version.currentVersionId(), version.id()), version.parsedKey() != null,
                version.markdownKey() != null && !version.markdownKey().isBlank(),
                fmt, DocumentFiles.previewTypeOf(fmt), previewReady, version.updatedAt());
    }

    /** 将数据库标识转换为浏览器可安全处理的字符串。 */
    private static String id(Long value) {
        return value == null ? null : value.toString();
    }

    /** 为幂等键及规范化请求计算摘要。 */
    private static String digest(String value) {
        return DocumentFiles.digest(value.getBytes(StandardCharsets.UTF_8));
    }
}
