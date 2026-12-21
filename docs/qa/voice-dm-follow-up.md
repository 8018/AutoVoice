# DM 和导航后续核查

基线为 dev 508822f7。以下是待核查项，本轮上传修复不改变这些行为。

- 导航入口。普通语音经过 VoiceBusinessService 和 ResponseDispatcher，再由 NavigationInputController 处理。面板点击和 SDK 回调有独立入口，部分共享 dm.tasks。核查文本 submitText 在 capture 后调用 abortActive 时，已有导航追问的快照是否失效。用语音、文本和点击分别验证相同选择、过期选择及迟到回调。
- 业务分发。普通轮次先经过 AdoptedInputHandler，返回 null 才继续按回复类型分发。空串表示静默消费。核对 BusinessHandler、流尾 intent 与实时对话的授权、幂等和遥测，验证一次动作至多执行一次。
- 身份语义。普通轮次中 recordId 和 turnId 常同值。列出录音、文本、点击、实时播放、任务 originRecordId 和 operationId 的生成点与映射，用跨轮追问、重连和异步回调验证。尚无证据表明名称差异本身造成串轮。
