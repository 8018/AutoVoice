package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.skill.DeviceActionCatalog;
import com.autovoice.server.contracts.skill.SkillRouter;
import com.autovoice.server.businesscatalog.VehicleAgentTools;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 首次启动自动在 Skill 平台中创建可编辑的车控（车窗）草稿技能，替代原先的 core-car-control 只读占位。
 * 通过 settings 幂等标记确保只初始化一次：管理员后续编辑、发布、停用或删除后重启不会覆盖。
 */
@Component
@ConditionalOnProperty(name = "autovoice.skill-manager.seed-builtin-car-control",
        havingValue = "true", matchIfMissing = true)
public class BuiltinCarControlSkillSeeder {

    public static final String SKILL_ID = "car-control";
    static final String SEEDED_SETTING_KEY = "builtin_platform_skill_seeded:" + SKILL_ID;

    private static final Logger LOG = LoggerFactory.getLogger(BuiltinCarControlSkillSeeder.class);

    private final SqliteSkillStore store;
    private final SkillPlatformService platform;

    public BuiltinCarControlSkillSeeder(SqliteSkillStore store, SkillPlatformService platform) {
        this.store = store;
        this.platform = platform;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seedIfNeeded() {
        if (store.getSetting(SEEDED_SETTING_KEY).isPresent()) return;
        if (platform.store().latestSkill(SKILL_ID) != null) {
            store.setSetting(SEEDED_SETTING_KEY, "1");
            return;
        }
        if (!platform.migrationAllowed()) {
            LOG.info("skip seeding {} because platform migration switch is blocked", SKILL_ID);
            return;
        }
        try {
            var routing = new SkillRouter.RoutingSpec(
                    List.of("车窗", "开窗", "关窗", "摇下"),
                    List.of("空调", "温度"),
                    false);
            var bindings = List.of(new SkillPlatformModel.ToolBinding(
                    DeviceActionCatalog.VEHICLE_SOURCE_ID, VehicleAgentTools.CAR_CONTROL, DeviceActionCatalog.VEHICLE_REVISION));
            var examples = List.of(
                    new StudioStore.Example("打开车窗", "车窗", VehicleAgentTools.CAR_CONTROL, "", List.of()),
                    new StudioStore.Example("别打开车窗", "", "", VehicleAgentTools.CAR_CONTROL, List.of()),
                    new StudioStore.Example("把“打开车窗”翻译成英文", "", "", VehicleAgentTools.CAR_CONTROL, List.of()));
            platform.saveSkill(new SkillPlatformApi.SkillInput(
                    SKILL_ID, 0, "car_control", "车控（车窗）",
                    "可配置的车窗云端兜底技能；端侧离线命令词优先，复杂表达走此技能调用 car_control 终局工具。",
                    "仅当用户明确要求打开或关闭车窗时调用 car_control（domain=window，action=power_on/power_off）。"
                            + "若用户是否定句（如“别打开车窗”“不要关窗”）、询问或转述，禁止调用工具，简短口语确认即可。"
                            + "不要通过 car_control 控制空调。",
                    bindings, examples, routing));
            store.setSetting(SEEDED_SETTING_KEY, "1");
            LOG.info("seeded editable platform skill {}", SKILL_ID);
        } catch (RuntimeException ex) {
            LOG.warn("failed to seed editable platform skill {}: {}", SKILL_ID, ex.getMessage());
        }
    }
}
