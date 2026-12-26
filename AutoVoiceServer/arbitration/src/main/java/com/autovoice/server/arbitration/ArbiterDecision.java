package com.autovoice.server.arbitration;

import com.autovoice.server.contracts.dialogue.Reply;

/**
 * 云端仲裁结果（双候选竞速：NLU命令 ∥ LLM）。
 *
 * @param reply       胜出回复（action：NLU/LLM 车控；text：LLM 闲聊或 safety 兜底）
 * @param reason      仲裁收敛原因：{@code nlu_won} / {@code llm_reply} /
 *                    {@code safety_timeout}。取消和轮次替代属于会话输出准入，不伪装成
 *                    无胜出者的仲裁决定
 * @param nluText NLU胜出时的识别原文，其余路径为 null（下行 asrText 用）
 */
public record ArbiterDecision(Reply reply, String reason, String nluText) {
}
