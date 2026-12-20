package com.yuzhuang.outbox.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuang.outbox.entity.OutboxEvent;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * Outbox 发件箱 Mapper。
 *
 * <p>除 MyBatis-Plus BaseMapper CRUD 外，提供 Outbox 可靠投递所需的状态流转语句。
 * 发布端采用<b>租约认领</b>治理多实例重复 XADD：
 * <ol>
 *   <li>{@link #selectClaimableBatch} 只取「未认领或租约已过期」的 PENDING 事件；</li>
 *   <li>{@link #claimById} 条件 UPDATE 原子认领（并发下恰有一个实例抢到租约并负责 XADD）；</li>
 *   <li>发布成功 {@link #markPublished}、失败 {@link #recordPublishFailure}、
 *       消费完成 {@link #markProcessed} 均清空租约（成功终态 / 失败延迟重试）。</li>
 * </ol>
 * 认领过期允许接管。Stream 发送与数据库确认分离，重复投递仍可能发生。
 */
@Mapper
public interface OutboxEventMapper extends BaseMapper<OutboxEvent> {

    @Select("SELECT LOCALTIMESTAMP")
    LocalDateTime databaseNow();

    @Select("SELECT * FROM t_outbox_event WHERE id = #{id} FOR UPDATE")
    OutboxEvent lockEvent(@Param("id") Long id);

    @Select("SELECT count(*) FROM t_event_inbox WHERE subscriber = #{subscriber} AND event_id = #{id}")
    int hasReceipt(@Param("subscriber") String subscriber, @Param("id") Long id);

    @Select("SELECT count(*) FROM t_event_inbox WHERE subscriber = #{subscriber} AND event_id = #{row.id} "
            + "AND tenant_id = #{row.tenantId} AND aggregate_id = #{row.aggregateId} AND event_type = #{row.eventType}")
    int receiptMatches(@Param("subscriber") String subscriber, @Param("row") OutboxEvent row);

    @Insert("INSERT INTO t_event_inbox (subscriber,event_id,tenant_id,first_stream_id,event_type,aggregate_id,result) "
            + "VALUES (#{subscriber},#{row.id},#{row.tenantId},#{streamId},#{row.eventType},#{row.aggregateId},#{result})")
    int recordReceipt(@Param("subscriber") String subscriber, @Param("row") OutboxEvent row,
                      @Param("streamId") String streamId, @Param("result") String result);

    @Update("<script>UPDATE t_event_quarantine SET last_seen = CURRENT_TIMESTAMP, attempts = attempts + 1 "
            + "WHERE stream_name = #{stream} AND subscriber = #{subscriber} AND record_id = #{record} "
            + "AND reason = #{reason} <choose><when test='id != null'>AND event_id = #{id}</when>"
            + "<otherwise>AND event_id IS NULL</otherwise></choose></script>")
    int repeatQuarantine(@Param("stream") String stream, @Param("subscriber") String subscriber,
                         @Param("record") String record, @Param("reason") String reason, @Param("id") Long id);

    @Insert("INSERT INTO t_event_quarantine (stream_name,subscriber,record_id,event_id,reason) "
            + "VALUES (#{stream},#{subscriber},#{record},#{id,jdbcType=BIGINT},#{reason})")
    int addQuarantine(@Param("stream") String stream, @Param("subscriber") String subscriber,
                      @Param("record") String record, @Param("id") Long id, @Param("reason") String reason);

    /**
     * 拉取一批可认领的待投递事件：status=PENDING、retry_count &lt; maxRetry、
     * 且「未认领」或「租约已过期」，按 id 升序取 limit 条。
     *
     * @param limit    批次上限
     * @param maxRetry 最大重试次数（超过不再拉取）
     * @param now      当前时刻（租约比较基准）
     * @return 可认领事件列表（可能为空）
     */
    @Select("SELECT id, tenant_id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, "
            + "claimed_at, lease_until, instance_id, created_at "
            + "FROM t_outbox_event "
            + "WHERE status = 'PENDING' AND retry_count < #{maxRetry} "
            + "  AND (next_attempt_at IS NULL OR next_attempt_at <= #{now}) "
            + "  AND (claimed_at IS NULL OR lease_until IS NULL OR lease_until <= #{now}) "
            + "ORDER BY id ASC "
            + "LIMIT #{limit}")
    List<OutboxEvent> selectClaimableBatch(@Param("limit") int limit,
                                           @Param("maxRetry") int maxRetry,
                                           @Param("now") LocalDateTime now);

    /** instanceId 对每次认领唯一，实例重启或同实例再次认领也必须更新。 */
    @Update("UPDATE t_outbox_event "
            + "SET delivery_generation = delivery_generation + 1, next_attempt_at = NULL, "
            + "claimed_at = #{claimedAt}, lease_until = #{leaseUntil}, instance_id = #{instanceId} "
            + "WHERE id = #{id} AND status = 'PENDING' AND retry_count < #{maxRetry} "
            + "  AND (next_attempt_at IS NULL OR next_attempt_at <= #{claimedAt}) "
            + "  AND (claimed_at IS NULL OR lease_until IS NULL OR lease_until <= #{claimedAt})")
    int claimById(@Param("id") Long id,
                  @Param("claimedAt") LocalDateTime claimedAt,
                  @Param("leaseUntil") LocalDateTime leaseUntil,
                  @Param("instanceId") String instanceId,
                  @Param("maxRetry") int maxRetry);

    String ACTIVE_LEASE = "WHERE id = #{id} AND status = 'PENDING' "
            + "AND instance_id = #{owner} AND lease_until > #{now}";

    @Update("UPDATE t_outbox_event "
            + "SET status = 'PUBLISHED', published_at = #{now}, stream_id = #{streamId}, claimed_at = NULL, lease_until = NULL, instance_id = NULL "
            + ACTIVE_LEASE)
    int markPublished(@Param("id") Long id, @Param("owner") String owner, @Param("now") LocalDateTime now,
                      @Param("streamId") String streamId);

    @Update("UPDATE t_outbox_event "
            + "SET retry_count = retry_count + 1, claimed_at = NULL, lease_until = NULL, instance_id = NULL, "
            + "next_attempt_at = CASE WHEN retry_count + 1 >= #{maxRetry} THEN NULL ELSE #{next} END, "
            + "status = CASE WHEN retry_count + 1 >= #{maxRetry} THEN 'FAILED' ELSE status END "
            + ACTIVE_LEASE)
    int recordPublishFailure(@Param("id") Long id, @Param("maxRetry") int maxRetry,
                             @Param("owner") String owner, @Param("now") LocalDateTime now,
                             @Param("next") LocalDateTime next);

    /** 只有已发布且内容仍匹配的记录允许进入已核对状态。早到的投递保留在 PEL。 */
    @Update("UPDATE t_outbox_event SET status = 'PROCESSED' "
            + "WHERE id = #{event.id} AND status = 'PUBLISHED' AND aggregate_type = 'ORDER' "
            + "AND tenant_id = #{event.tenantId} AND aggregate_id = #{event.aggregateId} "
            + "AND event_type = #{event.eventType} AND payload = #{event.payload}")
    int markProcessed(@Param("event") OutboxEvent event);

    /**
     * 按 id 游标拉取真实事件（阶段 D：大屏/工作台真实事件流）。
     *
     * <p>数据源即 Outbox 发件箱，事件与订单同事务落库，因此是「真实业务事件」而非客户端模拟。
     * 租户范围由服务端按已验证主体推导：{@code tenantIds} 为 {@code null} 表示全域
     * （仅平台管理员），为空集合时由服务层直接返回空列表（不查库）。
     *
     * @param tenantIds 可见租户集合（null=全域）
     * @param afterId   只取 id 大于该值的事件（首次可传 null）
     * @param limit     单次上限
     * @return 有游标时升序，无游标时倒序选取最近窗口，由服务恢复升序。
     */
    @Select("<script>"
            + "SELECT id, tenant_id, aggregate_type, aggregate_id, event_type, payload, status, "
            + "retry_count, created_at FROM t_outbox_event "
            + "<where>"
            + "  <if test='tenantIds != null and tenantIds.isEmpty()'> 1 = 0 </if>"
            + "  <if test='tenantIds != null and !tenantIds.isEmpty()'> tenant_id IN "
            + "    <foreach item='t' collection='tenantIds' open='(' separator=',' close=')'>#{t}</foreach>"
            + "  </if>"
            + "  <if test='afterId != null'> AND id &gt; #{afterId} </if>"
            + "</where>"
            + " ORDER BY id <choose><when test='afterId == null'>DESC</when>"
            + " <otherwise>ASC</otherwise></choose> LIMIT #{limit}"
            + "</script>")
    List<OutboxEvent> selectEventsAfter(@Param("tenantIds") Collection<String> tenantIds,
                                        @Param("afterId") Long afterId,
                                        @Param("limit") int limit);
}
