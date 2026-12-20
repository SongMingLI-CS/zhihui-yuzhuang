"""特产营销多 Agent 协同生成与合规质检编排服务。

流水线（对齐 docs 契约 ``POST /ai/v1/marketing/generate``）：

.. code-block:: text

   MarketingGenerateRequest
        │  租户由已核验的身份推导
        ▼
   ┌─────────────────┐
   │  TrendAgent      │  结合豫东民俗 / 老子文化 / 节气，提炼 2~3 个乡土切入点
   └────────┬────────┘
            ▼
   ┌─────────────────┐
   │  CopywriterAgent │  朋友圈 / 小红书 / 直播 → 差异化文案矩阵
   └────────┬────────┘
            ▼
   ┌──────────────────┐
   │  ComplianceAgent  │  广告法二次质检 → 合规评分 + 必要时脱敏
   └────────┬─────────┘
            ▼
   MarketingGenerateResponse
        （thought_chain + copies + compliance + review_status=PENDING_HUMAN_REVIEW）

使用共享模型客户端，每次请求独立记录各步骤来源。
仅演示环境允许回退模板。模型不可用或返回无效格式时，禁用模板的请求立即中止。
"""

from __future__ import annotations

import logging
from typing import Optional

from app.agents.marketing_agents import (
    ComplianceAgent,
    GenerationTrace,
    TemplateDisabledError,
    CopywriterAgent,
    TrendAgent,
    compliance_summary,
)
from app.config import Settings, get_settings
from app.llm.deepseek import DeepSeekChatClient, build_deepseek_chat
from app.schemas.marketing import (
    AgentThoughtNode,
    MarketingGenerateRequest,
    MarketingGenerateResponse,
)

logger = logging.getLogger(__name__)


class MarketingUnavailableError(RuntimeError):
    """营销生成不可用（生产未配置 LLM 密钥且不允许离线模板）。"""


class MarketingOrchestrator:
    """串联 TrendAgent → CopywriterAgent → ComplianceAgent 的营销生成编排器。"""

    def __init__(
        self,
        llm: Optional[DeepSeekChatClient] = None,
        *,
        settings: Optional[Settings] = None,
        force_offline: bool = False,
    ) -> None:
        cfg = settings or get_settings()
        self.settings = cfg
        self.force_offline = bool(force_offline)
        self.llm = llm if llm is not None else build_deepseek_chat()

        # 三个 Agent 共享同一 LLM 客户端与离线开关（复用 DeepSeek 单例）
        self.trend_agent = TrendAgent(self.llm, force_offline=self.force_offline)
        self.copywriter_agent = CopywriterAgent(self.llm, force_offline=self.force_offline)
        self.compliance_agent = ComplianceAgent()

        online = bool(getattr(self.llm, "available", False)) and not self.force_offline
        self.online = online
        logger.info(
            "MarketingOrchestrator 就绪（%s）：TrendAgent→CopywriterAgent→ComplianceAgent",
            "模型已配置" if online else ("离线模板" if cfg.mock_allowed else "不可用"),
        )

    async def generate(
        self,
        request: MarketingGenerateRequest,
        tenant_id: str = "global",
    ) -> MarketingGenerateResponse:
        """执行多 Agent 协同生成 + 合规质检全链路。

        模型不可用、输出格式无效或总时间到达时，依照本次运行模式决定能否降级。
        """
        if not self.online and not self.settings.mock_allowed:
            raise MarketingUnavailableError(
                "当前没有可用的营销模型"
            )

        trace = GenerationTrace(self.settings.mock_allowed)
        try:
            angles, trend_summary = await self.trend_agent.run(request, trace=trace)
            copies, copy_summary = await self.copywriter_agent.run(request, angles, trace=trace)
        except TemplateDisabledError as exc:
            raise MarketingUnavailableError("无法生成有效的渠道文案") from exc
        mode = "model" if not trace.templates else (
            "template" if len(trace.templates) == 1 + len(copies) else "mixed"
        )

        # 3) ComplianceAgent：广告法二次质检 + 脱敏替换
        compliance_report, sanitized_copies = self.compliance_agent.run(request, copies)

        thought_chain = [
            AgentThoughtNode(
                agent_name=self.trend_agent.agent_name,
                output_summary=trend_summary,
            ),
            AgentThoughtNode(
                agent_name=self.copywriter_agent.agent_name,
                output_summary=copy_summary,
            ),
            AgentThoughtNode(
                agent_name=self.compliance_agent.agent_name,
                output_summary=compliance_summary(compliance_report),
            ),
        ]

        logger.info("marketing_generated")

        return MarketingGenerateResponse(
            mode=mode,
            templateStages=trace.templates,
            thought_chain=thought_chain,
            copies=sanitized_copies,
            compliance=compliance_report,
        )


def build_marketing_orchestrator(**kwargs) -> MarketingOrchestrator:
    """按全局配置构建 :class:`MarketingOrchestrator` 的便捷工厂。"""
    return MarketingOrchestrator(**kwargs)


__all__ = [
    "MarketingOrchestrator",
    "MarketingUnavailableError",
    "build_marketing_orchestrator",
]
