package com.yuzhuang.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.auth.context.AuthContext;
import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.auth.security.SessionAccess;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.event.controller.EventStreamController;
import com.yuzhuang.event.dto.EventItem;
import com.yuzhuang.event.service.EventStreamService;
import com.yuzhuang.gov.service.GovScopeService;
import com.yuzhuang.outbox.entity.OutboxEvent;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import com.yuzhuang.web.exception.GlobalExceptionHandler;
import jakarta.servlet.AsyncEvent;
import org.junit.jupiter.api.AfterEach;
import org.springframework.mock.web.MockAsyncContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class OfflineEventWindowTest {
    private final OutboxEventMapper mapper = mock(OutboxEventMapper.class);
    private final GovScopeService grants = mock(GovScopeService.class);
    private final EventStreamService service = new EventStreamService(mapper, grants, new ObjectMapper());
    private final AuthPrincipal actor = AuthPrincipal.builder().userId(30L).role("GOVERNMENT").build();
    private final Set<String> allowed = Set.of("fixture");
    private final SessionAccess sessions = mock(SessionAccess.class);
    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);

    @AfterEach
    void clear() {
        AuthContext.clear();
    }

    @Test
    void resumeAcceptsOnlyVisibleReferencesWithAtMostOneBatchToReplay() {
        List<OutboxEvent> visible = LongStream.rangeClosed(0, 50).mapToObj(i -> {
            var row = new OutboxEvent();
            row.setId(200 - 2 * i);
            return row;
        }).toList();
        when(mapper.selectEventsAfter(allowed, null, 51)).thenReturn(visible);
        assertThat(service.requiresReset(allowed, 100, 50)).isFalse();
        assertThat(service.requiresReset(allowed, 200, 50)).isFalse();
        assertThat(service.requiresReset(allowed, 98, 50)).isTrue();
        assertThat(service.requiresReset(allowed, 101, 50)).isTrue();
        assertThat(service.requiresReset(allowed, 201, 50)).isTrue();
        clearInvocations(mapper);
        assertThat(service.requiresReset(Set.of(), 100, 50)).isTrue();
        verifyNoInteractions(mapper);
    }

    @Test
    void snapshotDiscardsRowsWhenGrantChangesDuringRead() {
        var current = new GovScopeService.ScopeResolution(false, allowed, "one");
        var removed = new GovScopeService.ScopeResolution(false, Set.of(), "none");
        when(grants.resolve(actor)).thenReturn(current, removed);
        var row = new OutboxEvent();
        row.setId(10L);
        row.setTenantId("fixture");
        when(mapper.selectEventsAfter(allowed, null, 60)).thenReturn(List.of(row));
        assertThatThrownBy(() -> service.recent(actor, null, 60)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("授权范围已变化");
        verify(grants, times(2)).resolve(actor);
    }

    @Test
    void scopeChangeWhileBatchWasInFlightClearsTheBrowserCursorAndClosesOnce() throws Exception {
        AuthContext.set(actor);
        var source = mock(EventStreamService.class);
        when(source.resolveScope(actor)).thenReturn(allowed).thenReturn(allowed).thenReturn(Set.of());
        when(source.recentByScope(allowed, null, 50)).thenReturn(List.of(EventItem.builder()
                .id(10L).summary("forbidden").tenantId("fixture").build()));
        var task = ArgumentCaptor.forClass(Runnable.class);
        var future = mock(ScheduledFuture.class);
        doReturn(future).when(scheduler).scheduleWithFixedDelay(task.capture(), eq(0L), eq(3L), eq(TimeUnit.SECONDS));
        var controller = new EventStreamController(source, scheduler, sessions);
        var api = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        var result = api.perform(get("/api/v1/events/stream")).andReturn();
        assertThat(controller.streamStats().active()).isOne();
        AuthContext.clear();
        task.getValue().run();
        task.getValue().run();
        String wire = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(wire).contains("event:reset\n", "id:\n", "data:scope\n").doesNotContain("forbidden", "event:event");
        verify(future, times(1)).cancel(false);
        assertThat(controller.streamStats()).isEqualTo(new EventStreamController.StreamStats(1, 0, Map.of("scope", 1L)));
    }

    @Test
    void servletTimeoutAndCompletionCallbacksCountOnlyOneClosure() throws Exception {
        AuthContext.set(actor);
        var source = mock(EventStreamService.class);
        when(source.resolveScope(actor)).thenReturn(allowed);
        var future = mock(ScheduledFuture.class);
        doReturn(future).when(scheduler).scheduleWithFixedDelay(any(), eq(0L), eq(3L), eq(TimeUnit.SECONDS));
        var controller = new EventStreamController(source, scheduler, sessions);
        var api = MockMvcBuilders.standaloneSetup(controller).build();
        var request = api.perform(get("/api/v1/events/stream")).andReturn().getRequest();
        var async = (MockAsyncContext) request.getAsyncContext();
        assertThat(async.getTimeout()).isEqualTo(TimeUnit.MINUTES.toMillis(5));
        var event = new AsyncEvent(async, async.getRequest(), async.getResponse());
        for (var listener : List.copyOf(async.getListeners())) listener.onTimeout(event);
        for (var listener : List.copyOf(async.getListeners())) listener.onComplete(event);
        verify(future, times(1)).cancel(false);
        assertThat(controller.streamStats()).isEqualTo(new EventStreamController.StreamStats(1, 0, Map.of("timeout", 1L)));
    }

    @Test
    void rejectedSchedulingLeavesNoActiveStreamAndExposesNoInternalMessage() {
        AuthContext.set(actor);
        when(scheduler.scheduleWithFixedDelay(any(), anyLong(), anyLong(), any()))
                .thenThrow(new RejectedExecutionException("internal-marker"));
        var controller = new EventStreamController(service, scheduler, sessions);
        when(grants.resolve(actor)).thenReturn(new GovScopeService.ScopeResolution(false, allowed, "one"));
        assertThatThrownBy(() -> controller.stream(null)).isInstanceOfSatisfying(BusinessException.class, failure -> {
            assertThat(failure.getCode()).isEqualTo(ResultCode.DEPENDENT_SERVICE_ERROR.getCode());
            assertThat(failure.getMessage()).doesNotContain("internal-marker");
        });
        assertThat(controller.streamStats()).isEqualTo(new EventStreamController.StreamStats(1, 0, Map.of("scheduler", 1L)));
    }

    @Test
    void revokedImmediatelyBeforeFuturePublicationStillCancelsTheTask() {
        AuthContext.set(actor);
        when(grants.resolve(actor)).thenReturn(new GovScopeService.ScopeResolution(false, allowed, "one"));
        var future = mock(ScheduledFuture.class);
        doThrow(new BusinessException(ResultCode.UNAUTHORIZED)).when(sessions).requireCurrent(actor, false);
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return future;
        }).when(scheduler).scheduleWithFixedDelay(any(), eq(0L), eq(3L), eq(TimeUnit.SECONDS));
        var controller = new EventStreamController(service, scheduler, sessions);
        controller.stream(null);
        verify(future).cancel(false);
        verifyNoInteractions(mapper);
        assertThat(controller.streamStats()).isEqualTo(new EventStreamController.StreamStats(1, 0, Map.of("session", 1L)));
    }
}
