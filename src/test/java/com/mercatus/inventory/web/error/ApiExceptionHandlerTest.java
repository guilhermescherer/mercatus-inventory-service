package com.mercatus.inventory.web.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void pathWithoutHandlerIs404() {
        ProblemDetail problem = handler.framework(new NoResourceFoundException(HttpMethod.GET, "/api/v1/x/", "x/"));

        assertThat(problem.getStatus()).isEqualTo(404);
        assertThat(problem.getDetail()).isEqualTo("Resource not found");
    }

    @Test
    void unsupportedContentTypeIs415() {
        ProblemDetail problem = handler.framework(
                new HttpMediaTypeNotSupportedException(MediaType.TEXT_PLAIN, List.of(MediaType.APPLICATION_JSON)));

        assertThat(problem.getStatus()).isEqualTo(415);
        assertThat(problem.getDetail()).isEqualTo("Unsupported Media Type");
    }

    @Test
    void unsupportedMethodIs405() {
        ProblemDetail problem = handler.framework(new HttpRequestMethodNotSupportedException("PATCH"));

        assertThat(problem.getStatus()).isEqualTo(405);
        assertThat(problem.getDetail()).isEqualTo("Method Not Allowed");
    }

    @Test
    void unacceptableResponseTypeIs406() {
        ProblemDetail problem = handler.framework(new HttpMediaTypeNotAcceptableException("application/xml"));

        assertThat(problem.getStatus()).isEqualTo(406);
    }

    @Test
    void anythingElseIs500WithoutLeakingDetails() {
        ProblemDetail problem = handler.unexpected(new IllegalStateException("database password is wrong"));

        assertThat(problem.getStatus()).isEqualTo(500);
        assertThat(problem.getDetail()).isEqualTo("Unexpected server error");
    }
}
