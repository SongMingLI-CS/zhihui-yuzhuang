package com.yuzhuang.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.channel.adapter.ChannelAdapter;
import com.yuzhuang.channel.adapter.ChannelAdapterRegistry;
import com.yuzhuang.channel.adapter.ChannelSignatureVerifier;
import com.yuzhuang.channel.controller.ChannelNotifyController;
import com.yuzhuang.common.api.ApiResponse;
import com.yuzhuang.common.constant.HeaderNames;
import com.yuzhuang.common.context.TenantContext;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.common.trace.TraceContext;
import com.yuzhuang.web.exception.GlobalExceptionHandler;
import com.yuzhuang.web.filter.TenantContextFilter;
import com.yuzhuang.web.filter.TraceIdFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Only random synthetic values. Capture MDC at append time, before finally clears it. */
class OfflineTraceTest {
    private static final String TRACE = HeaderNames.X_REQUEST_ID;
    private final TraceIdFilter trace = new TraceIdFilter();
    private final GlobalExceptionHandler errors = new GlobalExceptionHandler();
    private final ObjectMapper json = new ObjectMapper();
    private final Logger logger = (Logger) LoggerFactory.getLogger("com.yuzhuang");
    private final String address = marker();
    private final String intent = marker();
    private final String detail = marker();
    private final String tenant = marker();
    private final String path = marker();
    private final List<String> events = new ArrayList<>();
    private final AppenderBase<ILoggingEvent> capture = new AppenderBase<>() {
        @Override protected void append(ILoggingEvent event) {
            events.add(event.getFormattedMessage() + " " + event.getMDCPropertyMap()
                    + (event.getThrowableProxy() == null ? "" : event.getThrowableProxy().getMessage()));
        }
    };

    private static String marker() {
        return UUID.randomUUID().toString();
    }

    @BeforeEach void attach() {
        capture.start();
        logger.addAppender(capture);
    }

    @AfterEach void detach() {
        logger.detachAppender(capture);
        capture.stop();
        TraceContext.clear();
        TenantContext.clear();
        clean(events.toString());
    }

    private void clean(String text) {
        assertFalse(List.of(address, intent, detail, tenant, path).stream().anyMatch(text::contains),
                "synthetic field escaped");
    }

    private void check(ResponseEntity<ApiResponse<Void>> result, ResultCode code) throws IOException {
        assertEquals(code.getHttpStatus(), result.getStatusCode());
        assertEquals(code.getCode(), result.getBody().getCode());
        assertTrue(code.getMessage().equals(result.getBody().getMessage()), "unexpected public message");
        assertNull(result.getBody().getData());
        clean(json.writeValueAsString(result.getBody()));
    }

    private String exercise(String... ids) throws Exception {
        var request = new MockHttpServletRequest("POST", "/" + path);
        var response = new MockHttpServletResponse();
        for (var id : ids) request.addHeader(TRACE, id);
        request.addHeader(HeaderNames.X_TENANT_ID, tenant);
        request.addHeader("X-Idempotency-Key", intent);
        request.setContent(json.writeValueAsBytes(java.util.Map.of("address", address)));
        trace.doFilter(request, response, (req, resp) ->
                new TenantContextFilter().doFilter(req, resp, (inner, out) -> {
                    assertTrue(tenant.equals(TenantContext.getTenantId()));
                    assertTrue(MDC.get(TenantContext.MDC_TENANT_ID) == null, "untrusted tenant in logs");
                    var current = response.getHeader(TRACE);
                    assertEquals(current, TraceContext.getRequestId());
                    assertEquals(current, MDC.get(TraceContext.MDC_REQUEST_ID));
                    assertEquals(current, ApiResponse.success().getRequestId());
                    response.setStatus(201);
                }));
        assertNull(MDC.get(TraceContext.MDC_REQUEST_ID));
        assertEquals(TenantContext.DEFAULT_TENANT_ID, TenantContext.getTenantId());
        String id = response.getHeader(TRACE);
        assertNotEquals(id, TraceContext.getRequestId());
        return id;
    }

    @Test void validIdReachesHeaderBodyAndCompletionLog() throws Exception {
        var valid = "trace.OK_-" + "0".repeat(54);
        assertEquals(valid, exercise(valid));
        assertTrue(events.stream().anyMatch(e -> e.contains(valid) && e.contains("status=201")));
    }

    @Test void missingInvalidOversizedOrRepeatedIdsAreReplaced() throws Exception {
        var ids = List.of(exercise(), exercise(""), exercise(path + " "), exercise("z".repeat(65)),
                exercise(path, path), exercise(path, intent), exercise(path + "," + intent));
        assertEquals(ids.size(), ids.stream().distinct().count());
        assertTrue(ids.stream().allMatch(id -> id.matches("req-[0-9a-f-]{36}")));
    }

    @Test void reusedThreadsDoNotCrossRequests() throws Exception {
        var pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<String>> ids = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String id = "trace-" + i;
                ids.add(pool.submit(() -> exercise(id)));
            }
            for (int i = 0; i < ids.size(); i++) assertEquals("trace-" + i, ids.get(i).get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void cleanupAlsoRunsWhenWritingTheHeaderFails() {
        var request = new MockHttpServletRequest();
        request.addHeader(TRACE, "trace-header");
        var response = new MockHttpServletResponse() {
            @Override public void setHeader(String name, String value) {
                throw new IllegalStateException(detail);
            }
        };
        assertThrows(IllegalStateException.class, () -> trace.doFilter(request, response,
                (req, res) -> fail("request continued after header failure")));
        assertNull(MDC.get(TraceContext.MDC_REQUEST_ID));
        assertNotEquals("trace-header", TraceContext.getRequestId());
    }

    @Test void chainFailureNeverLogsAnExceptionMessageOrReportsSuccess() {
        var request = new MockHttpServletRequest();
        request.addHeader(TRACE, "trace-interrupted");
        var response = new MockHttpServletResponse();
        assertThrows(IOException.class, () -> trace.doFilter(request, response, (req, res) -> {
            throw new IOException(detail);
        }));
        assertNull(MDC.get(TraceContext.MDC_REQUEST_ID));
        assertTrue(events.stream().anyMatch(e -> e.contains("trace-interrupted") && e.contains("interrupted")));
        assertFalse(events.stream().anyMatch(e -> e.contains("status=200")));
    }

    @Test void businessErrorHasSafeBodyAndSameRequestIdentity() throws Exception {
        var request = new MockHttpServletRequest();
        request.addHeader(TRACE, "trace-business");
        var response = new MockHttpServletResponse();
        trace.doFilter(request, response, (req, res) -> {
            var result = errors.handleBusinessException(new BusinessException(ResultCode.INTENT_MISMATCH, intent));
            check(result, ResultCode.INTENT_MISMATCH);
            assertEquals(response.getHeader(TRACE), result.getBody().getRequestId());
            response.setStatus(result.getStatusCode().value());
        });
        assertTrue(events.stream().anyMatch(e -> e.contains("trace-business") && e.contains("B2006")));
    }

    @Test void rejectedValuesAndValidationMessagesNeverBecomePublic() throws Exception {
        var invalid = new BindException(new Object(), "input");
        invalid.addError(new FieldError("input", "address", address, true, null, null, detail));
        check(errors.handleBindException(invalid), ResultCode.PARAM_ERROR);
    }

    @Test void unknownAndSuccessCodesCannotBecomeSuccessfulFailures() throws Exception {
        for (String code : new String[]{detail, null, "00000"}) {
            check(errors.handleBusinessException(new BusinessException(code, address)), ResultCode.SYSTEM_ERROR);
        }
        check(errors.handleException(new IOException(detail)), ResultCode.SYSTEM_ERROR);
        check(errors.handleRequestError(new IllegalArgumentException(address)), ResultCode.PARAM_ERROR);
    }

    @Test void channelRejectionsDoNotReflectExternalInputOrInternalReasons() throws Exception {
        var registry = mock(ChannelAdapterRegistry.class);
        var controller = new ChannelNotifyController(registry);
        var adapter = mock(ChannelAdapter.class);
        when(registry.find(path)).thenReturn(Optional.empty());
        check(controller.notify(path, address, intent, detail), ResultCode.NOT_FOUND);
        when(registry.find(path)).thenReturn(Optional.of(adapter));
        when(adapter.disabledReason()).thenReturn(detail);
        check(controller.notify(path, address, intent, detail), ResultCode.CHANNEL_NOT_CONFIGURED);
        verify(adapter, never()).verifySignature(anyString(), anyString(), anyString(), anyLong());
        when(adapter.enabled()).thenReturn(true);
        when(adapter.verifySignature(eq(address), eq(detail), eq(intent), anyLong()))
                .thenReturn(ChannelSignatureVerifier.Result.EXPIRED, ChannelSignatureVerifier.Result.OK);
        check(controller.notify(path, address, intent, detail), ResultCode.FORBIDDEN);
        check(controller.notify(path, address, intent, detail), ResultCode.CHANNEL_INTAKE_NOT_IMPLEMENTED);
    }
}
