package com.dezxxx.webhook.security;

import com.dezxxx.webhook.exception.ErrorCode;
import com.dezxxx.webhook.exception.ProblemBodyFactory;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

// a filter answers before Spring MVC, so @RestControllerAdvice does not see its errors
@Component
@RequiredArgsConstructor
public class SecurityErrorWriter {

    private final ObjectMapper objectMapper;
    private final ProblemBodyFactory problemBodyFactory;

    public void write(HttpServletRequest request, HttpServletResponse response, ErrorCode code) throws IOException {
        response.setStatus(code.getStatus().value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(),
                problemBodyFactory.problemBody(code, request.getRequestURI()));
    }
}
