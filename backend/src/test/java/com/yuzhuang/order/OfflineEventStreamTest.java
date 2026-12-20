package com.yuzhuang.order;

import com.yuzhuang.auth.context.AuthContext;
import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.event.controller.EventStreamController;
import com.yuzhuang.event.dto.EventItem;
import com.yuzhuang.event.service.EventStreamService;
import com.yuzhuang.web.exception.GlobalExceptionHandler;
import com.yuzhuang.web.security.AuthGuardInterceptor;
import com.yuzhuang.web.security.EndpointSecurityPolicy;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.async.WebAsyncManager;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.method.HandlerMethod;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Spring MVC standalone dispatch with a manually advanced scheduler. No network or broker. */
class OfflineEventStreamTest {
    private final com.yuzhuang.auth.security.SessionAccess sessions =
            mock(com.yuzhuang.auth.security.SessionAccess.class);
    private final EventStreamService events = mock(EventStreamService.class);
    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    private final ScheduledFuture<?> future = mock(ScheduledFuture.class);
    private final AuthPrincipal principal = AuthPrincipal.builder().role("GOVERNMENT").userId(12L).build();
    private final Set<String> scope = Set.of("shop-a");
    private final ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        AuthContext.set(principal);
        doReturn(future).when(scheduler).scheduleWithFixedDelay(task.capture(), eq(0L), eq(3L), eq(SECONDS));
        when(events.resolveScope(principal)).thenReturn(scope);
        mvc = MockMvcBuilders.standaloneSetup(new EventStreamController(events, scheduler, sessions))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach
    void clear() {
        AuthContext.clear();
    }

    @Test
    void browserResumesAtLastEventIdThenUsesLastSuccessfulSend() throws Exception {
        when(events.recentByScope(scope, 8L, 50)).thenReturn(List.of(
                EventItem.builder().id(9L).tenantId("shop-a").status("PENDING").build()));
        var request = mvc.perform(get("/api/v1/events/stream").header("Last-Event-ID", "8"))
                .andExpect(request().asyncStarted()).andReturn();
        AuthContext.clear();
        task.getValue().run();
        task.getValue().run();
        String stream = request.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(stream).contains("id:9\n", "event:event\n", "\"id\":9").doesNotContain("payload");
        verify(events).recentByScope(scope, 8L, 50);
        verify(events).recentByScope(scope, 9L, 50);
    }

    @Test
    void revokedScopeSendsResetBeforeAnotherRead() throws Exception {
        var result = mvc.perform(get("/api/v1/events/stream")).andExpect(request().asyncStarted()).andReturn();
        AuthContext.clear();
        task.getValue().run();
        when(events.resolveScope(principal)).thenReturn(Set.of());
        task.getValue().run();
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("event:reset\n", "id:\n");
        verify(events, times(1)).recentByScope(any(), any(), anyInt());
        verify(future).cancel(false);
    }

    @Test
    void revokeDuringTheDatabaseReadDiscardsTheBufferedBatch() throws Exception {
        when(events.recentByScope(scope, null, 50)).thenAnswer(invocation -> {
            doThrow(new IllegalStateException("session changed")).when(sessions).requireCurrent(principal, false);
            return List.of(EventItem.builder().id(42L).tenantId("shop-a").status("PENDING").build());
        });
        var result = mvc.perform(get("/api/v1/events/stream")).andExpect(request().asyncStarted()).andReturn();
        AuthContext.clear();
        task.getValue().run();
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain("event:event");
        verify(future).cancel(false);
    }

    @Test
    void onlyTheCommittedPreviouslyAuthorizedStreamCanCompleteAsynchronously() throws Exception {
        var guard = new AuthGuardInterceptor(new EndpointSecurityPolicy(), sessions);
        var request = new MockHttpServletRequest("GET", "/api/v1/events/stream");
        var response = new MockHttpServletResponse();
        var controller = new EventStreamController(events, scheduler, sessions);
        var handler = new HandlerMethod(controller, "stream", String.class);
        var other = new HandlerMethod(controller, "recent", Long.class, Integer.class);
        request.setDispatcherType(DispatcherType.REQUEST);
        assertThat(guard.preHandle(request, response, handler)).isTrue();
        AuthContext.clear();
        request.setDispatcherType(DispatcherType.ASYNC);
        assertThatThrownBy(() -> guard.preHandle(request, response, handler))
                .isInstanceOf(BusinessException.class);
        response.flushBuffer();
        assertThatThrownBy(() -> guard.preHandle(request, response, handler))
                .isInstanceOf(BusinessException.class);
        var completion = mock(WebAsyncManager.class);
        when(completion.hasConcurrentResult()).thenReturn(true);
        request.setAttribute(WebAsyncUtils.WEB_ASYNC_MANAGER_ATTRIBUTE, completion);
        assertThatThrownBy(() -> guard.preHandle(request, response, other))
                .isInstanceOf(BusinessException.class);
        assertThat(guard.preHandle(request, response, handler)).isTrue();
        request.setDispatcherType(DispatcherType.REQUEST);
        assertThatThrownBy(() -> guard.preHandle(request, response, handler))
                .isInstanceOf(BusinessException.class);
        var fresh = new MockHttpServletRequest("GET", "/api/v1/events/stream");
        fresh.setDispatcherType(DispatcherType.ASYNC);
        fresh.setAttribute(WebAsyncUtils.WEB_ASYNC_MANAGER_ATTRIBUTE, completion);
        assertThatThrownBy(() -> guard.preHandle(fresh, response, handler))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void streamHandshakeUsesTheSameJsonErrorContractAsOtherHttpRequests() throws Exception {
        AuthContext.clear();
        var guard = new AuthGuardInterceptor(new EndpointSecurityPolicy(), sessions);
        var endpoint = MockMvcBuilders.standaloneSetup(new EventStreamController(events, scheduler, sessions))
                .addInterceptors(guard).setControllerAdvice(new GlobalExceptionHandler()).build();
        var response = endpoint.perform(get("/api/v1/events/stream").accept("text/event-stream"))
                .andExpect(status().isUnauthorized()).andReturn().getResponse();
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("A1002");
        verifyNoInteractions(scheduler);
    }

    @Test
    void invalidCursorDoesNotAllocateAWorker() throws Exception {
        for (String id : List.of("bad", "-1", "1.2", "9223372036854775808")) {
            mvc.perform(get("/api/v1/events/stream").header("Last-Event-ID", id))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(scheduler);
    }
    @Test
    void sessionRevocationStopsTheScheduledWorker() throws Exception {
        mvc.perform(get("/api/v1/events/stream")).andExpect(request().asyncStarted());
        doThrow(new IllegalStateException("no longer active")).when(sessions).requireCurrent(principal, false);
        task.getValue().run();
        verify(future).cancel(false);
        verify(events, never()).recentByScope(any(), any(), anyInt());
    }
}
