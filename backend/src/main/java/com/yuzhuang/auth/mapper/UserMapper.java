package com.yuzhuang.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuang.auth.entity.User;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import com.yuzhuang.auth.context.AuthPrincipal;

import java.time.LocalDateTime;

/**
 * 用户/账号 Mapper。
 */
@Mapper
public interface UserMapper extends BaseMapper<User> {

    /** null means no active account with the exact signed identity and revision. */
    @Select("SELECT must_change_password FROM v_active_session WHERE user_id = #{userId} "
            + "AND username = #{username} AND tenant_id = #{tenantId} AND role = #{role} "
            + "AND security_revision = #{securityRevision} "
            + "AND NOT EXISTS (SELECT 1 FROM t_revoked_session WHERE fingerprint = #{sessionFingerprint,jdbcType=VARCHAR})")
    Boolean sessionState(AuthPrincipal principal);

    @Insert("INSERT INTO t_revoked_session(fingerprint, expires_at_epoch) "
            + "VALUES (#{sessionFingerprint}, #{expiresAt}) ON CONFLICT DO NOTHING")
    int revokeSession(AuthPrincipal principal);

    @Delete("DELETE FROM t_revoked_session WHERE fingerprint IN ("
            + "SELECT fingerprint FROM t_revoked_session WHERE expires_at_epoch < #{cutoff} "
            + "ORDER BY expires_at_epoch, fingerprint LIMIT 128)")
    int pruneExpiredSessions(@Param("cutoff") long cutoff);

    // Use the row value at update time. PostgreSQL serializes overlapping updates
    // on the same row. A reset or disable invalidates the previous observation.
    @Update("UPDATE t_user SET failed_login_count = CASE WHEN locked_until IS NOT NULL THEN 1 "
            + "ELSE failed_login_count + 1 END, locked_until = CASE WHEN "
            + "(CASE WHEN locked_until IS NOT NULL THEN 1 ELSE failed_login_count + 1 END) >= #{threshold} "
            + "THEN #{until} ELSE NULL END, updated_at = #{now} WHERE id = #{id} AND status = 'ACTIVE' "
            + "AND security_revision = #{revision} AND (locked_until IS NULL OR locked_until <= #{now})")
    int failedLogin(@Param("id") Long id, @Param("revision") Long revision,
                    @Param("now") LocalDateTime now, @Param("until") LocalDateTime until,
                    @Param("threshold") int threshold);

    @Update("UPDATE t_user SET failed_login_count = 0, locked_until = NULL, last_login_at = #{now}, "
            + "updated_at = #{now} WHERE id = #{id} AND status = 'ACTIVE' AND security_revision = #{revision} "
            + "AND (locked_until IS NULL OR locked_until <= #{now})")
    int successfulLogin(@Param("id") Long id, @Param("revision") Long revision,
                        @Param("now") LocalDateTime now);

    @Update("UPDATE t_user SET status = #{status}, updated_at = #{now}, security_revision = security_revision + 1, "
            + "disabled_at = CASE WHEN #{status} = 'DISABLED' THEN #{now} ELSE NULL END, "
            + "disabled_reason = CASE WHEN #{status} = 'DISABLED' THEN #{reason,jdbcType=VARCHAR} ELSE NULL END "
            + "WHERE id = #{id} AND security_revision = #{revision}")
    int reviseStatus(@Param("id") Long id, @Param("revision") Long revision, @Param("status") String status,
                     @Param("now") LocalDateTime now, @Param("reason") String reason);

    @Update("UPDATE t_user SET password_hash = #{encoded}, must_change_password = #{mustChange}, "
            + "password_updated_at = #{now}, updated_at = #{now}, failed_login_count = 0, locked_until = NULL, "
            + "security_revision = security_revision + 1 WHERE id = #{id} AND security_revision = #{revision}")
    int revisePassword(@Param("id") Long id, @Param("revision") Long revision, @Param("encoded") String encoded,
                       @Param("mustChange") boolean mustChange, @Param("now") LocalDateTime now);

    @Update("UPDATE t_user SET security_revision = security_revision + 1 "
            + "WHERE id = #{id} AND security_revision = #{revision}")
    int reviseScope(@Param("id") Long id, @Param("revision") Long revision);
}
