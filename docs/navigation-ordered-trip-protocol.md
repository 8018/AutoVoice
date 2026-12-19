# 有序导航命令扩展 v1

> 有序行程操作要同时验证任务身份、候选版本、确认与取消。协议字段和设备结果分别取证。 参见 [AutoVoice 端云网关协议（Gateway Protocol）](../shared/protocol.md)、[导航统一验收手册](qa/navigation-unification-acceptance.md)。

客户端安装完整业务消费者时在 hello 同时声明 `business_dialogue_v1` 和 `navigation_ordered_trip_v1`。网关仅在当前连接业务协议已协商时确认扩展，并将结果写入该连接的 SessionContext；重复 hello 不改变能力，恢复会话不继承上一连接能力。来源策略使用该属性决定能否提供完整行程。旧 NAVIGATE 命令及冻结 v1 语料保持兼容。

`NAVIGATE_TRIP` 保留 commandId 和 destination，另含 1–4 个 `waypoints`，每点独立带 label/latitude/longitude/coordinateSystem。目的地不包含在途经点中；顺序属于命令身份。未知字段、非法坐标、重复点、空列表、超过上限均拒绝，不能降级成只导航终点。原 NAVIGATE 不接受 waypoints。完整约束见 shared/contracts/business-dialogue.schema.json，新增语料为 shared/fixtures/business-dialogue-ordered-trip-v1.json。

手机命令适配器创建完整行程及实时授权，绑定所有点的顺序和值；执行器只交给保留授权的嵌入式地图入口。不会交给无授权旧草稿或外部 URI。初次规划先等显式选路；行中变更仍是草稿→独立预览→明确确认。改点/改序不得沿用原命令授权。高德适配器按每个点各自的坐标系转换，包含首次算路的所有途经点。

这是补能业务的协议与设备执行基础，不代表已接入车辆/充电桩来源。补能草稿展示、选择时来源重读、重新计算和精确行程采用已在独立策略与实际装配批通过受控来源测试，见qa/navigation-completion-runs/20261203-charging-execution/README.md。真实数据源缺失时不生成执行授权；普通模型 slots、合成数据和网页描述都不能代替来源。
