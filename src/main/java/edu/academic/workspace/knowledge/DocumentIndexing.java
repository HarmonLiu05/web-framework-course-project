package edu.academic.workspace.knowledge;

import edu.academic.workspace.common.ApiException;
import edu.academic.workspace.infrastructure.ai.AiGateway;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

@Service
class DocumentIndexing {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentIndexing.class);
    private final Documents documents;
    private final DocumentParsing parsing;
    private final AiGateway ai;
    private final Executor executor;

    DocumentIndexing(Documents documents, DocumentParsing parsing, AiGateway ai,
                     @Qualifier("documentExecutor") Executor executor) {
        this.documents = documents;
        this.parsing = parsing;
        this.ai = ai;
        this.executor = executor;
    }

    @EventListener(ApplicationReadyEvent.class)
    void recoverInterruptedJobs() {
        documents.markInterrupted();
    }

    Documents.Document start(long userId, long courseId, long documentId, boolean consent) {
        documents.require(userId, courseId, documentId);
        if (!consent) {
            throw ApiException.badRequest("请确认同意将文档文本发送至向量服务。");
        }
        ai.requireEmbeddingAvailable();
        var requested = documents.claim(userId, courseId, documentId);
        if (requested.isPresent()) {
            Documents.Work work = requested.get();
            try {
                executor.execute(() -> index(userId, work));
            } catch (TaskRejectedException ex) {
                documents.fail(work, "索引队列已满，请稍后重试。");
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "索引队列已满，请稍后重试。");
            }
        }
        return documents.require(userId, courseId, documentId);
    }

    private void index(long userId, Documents.Work work) {
        try {
            var current = documents.indexingFile(work);
            if (current.isEmpty()) {
                return;
            }
            List<DocumentParsing.Fragment> fragments;
            try (var file = current.get()) {
                fragments = parsing.parse(file.format(), file.path());
            }
            var chunks = new ArrayList<Documents.Embedded>(fragments.size());
            int batchSize = ai.embeddingBatchSize();
            int dimension = -1;
            for (int start = 0; start < fragments.size(); start += batchSize) {
                if (!documents.isIndexing(work)) {
                    return;
                }
                var batch = fragments.subList(start, Math.min(start + batchSize, fragments.size()));
                var vectors = ai.embed(userId, batch.stream().map(DocumentParsing.Fragment::text).toList());
                for (int i = 0; i < batch.size(); i++) {
                    float[] vector = vectors.get(i);
                    if (dimension != -1 && vector.length != dimension) {
                        throw new ApiException(HttpStatus.BAD_GATEWAY, "向量服务响应的维度不一致。");
                    }
                    dimension = vector.length;
                    chunks.add(new Documents.Embedded(batch.get(i), vector));
                }
            }
            documents.complete(work, ai.embeddingProfile(), chunks);
        } catch (ApiException ex) {
            documents.fail(work, ex.getMessage());
        } catch (RuntimeException | java.io.IOException ex) {
            LOG.warn("Indexing failed for document {} version {}", work.id(), work.version(), ex);
            documents.fail(work, "索引失败，请重试。");
        }
    }
}

@Configuration
class DocumentExecutorConfiguration {
    @Bean
    ThreadPoolTaskExecutor documentExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(16);
        executor.setThreadNamePrefix("document-index-");
        return executor;
    }
}
