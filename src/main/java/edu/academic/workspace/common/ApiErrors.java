package edu.academic.workspace.common;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

@RestControllerAdvice
class ApiErrors {
    record ErrorBody(String message) {}

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorBody> domainError(ApiException error) {
        return ResponseEntity.status(error.status()).body(new ErrorBody(error.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ErrorBody> validationError(MethodArgumentNotValidException error) {
        var field = error.getBindingResult().getFieldError();
        String message = field == null ? "请检查表单内容。" : field.getDefaultMessage();
        return domainError(ApiException.badRequest(message));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, ServletRequestBindingException.class,
        MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> invalidRequest(Exception error) {
        return domainError(ApiException.badRequest("请求字段缺失或格式错误。"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ErrorBody> oversized() {
        return domainError(new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "文件超过上传大小限制。"));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ErrorBody> integrityError(DataIntegrityViolationException error) {
        return domainError(ApiException.conflict("关联数据可能已变更，请刷新页面后重试。"));
    }
}
