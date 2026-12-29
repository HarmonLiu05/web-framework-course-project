package edu.academic.workspace.agent;

import edu.academic.workspace.identity.AcademicUser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/agent/weixin/files")
class WorkspaceFilesController {
    record Preview(String name, String text) {}

    private final WorkspaceFiles files;

    WorkspaceFilesController(WorkspaceFiles files) {
        this.files = files;
    }

    @GetMapping
    List<WorkspaceFiles.Entry> list(@AuthenticationPrincipal AcademicUser user) {
        return files.list(user.id(), 100);
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    WorkspaceFiles.Entry upload(@AuthenticationPrincipal AcademicUser user, @RequestParam UUID uploadId,
                                @RequestParam MultipartFile file) throws IOException {
        if (file.getSize() > WorkspaceFiles.MAX_BYTES) {
            throw edu.academic.workspace.common.ApiException.badRequest("工作区单个文件最多 12 MB。");
        }
        return files.store(user.id(), uploadId, file.getOriginalFilename(), file.getBytes(), WorkspaceFiles.Source.WEB);
    }

    @GetMapping("/{id}/preview")
    Preview preview(@AuthenticationPrincipal AcademicUser user, @PathVariable UUID id) {
        var data = files.file(user.id(), id);
        return new Preview(data.entry().name(), files.preview(data, 16000));
    }

    @GetMapping("/{id}/download")
    ResponseEntity<byte[]> download(@AuthenticationPrincipal AcademicUser user, @PathVariable UUID id) {
        var data = files.file(user.id(), id);
        String disposition = ContentDisposition.attachment().filename(data.entry().name(), StandardCharsets.UTF_8).build().toString();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition).body(data.bytes());
    }
}
