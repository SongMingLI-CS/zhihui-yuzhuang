package com.yuzhuang.auth.security;

import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.auth.mapper.UserMapper;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import org.springframework.stereotype.Service;

import java.time.Instant;

/** Server-side state is authoritative even for an otherwise valid session. */
@Service
public class SessionAccess {
    private final UserMapper users;

    public SessionAccess(UserMapper users) {
        this.users = users;
    }

    public void requireCurrent(AuthPrincipal principal, boolean selfService) {
        if (principal == null || principal.getUserId() == null || principal.getSecurityRevision() == null
                || principal.getExpiresAt() == null || principal.getExpiresAt() <= Instant.now().getEpochSecond()) {
            throw new BusinessException(ResultCode.UNAUTHORIZED);
        }
        Boolean mustChange;
        try {
            mustChange = users.sessionState(principal);
        } catch (RuntimeException unavailable) {
            throw new BusinessException(ResultCode.DEPENDENT_SERVICE_ERROR, "会话状态暂不可用");
        }
        if (mustChange == null) throw new BusinessException(ResultCode.UNAUTHORIZED);
        if (mustChange && !selfService) {
            throw new BusinessException(ResultCode.FORBIDDEN, "请先修改初始密码");
        }
    }
}
