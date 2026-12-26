package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.contracts.tools.ToolExecutionTraits;

import java.util.Set;

final class NavigationToolSchema {
    private NavigationToolSchema() {}

    static final String NAME = "resolve_navigation";
    static final Set<String> SOURCE_TOOLS = Set.of(
            "maps_text_search", "maps_around_search", "maps_regeocode", "maps_geo", "maps_search_detail");

    static final FunctionTool TOOL = new FunctionTool(NAME,
            "解析地点和明确的搜索范围；每站展示最多三个候选。多地点必须按原顺序完整传入，家和公司分别使用“家”和“公司”。保留所有明确条件。不要把未知营业或空闲状态说成已验证。",
            """
            {"type":"object","properties":{
             "destinations":{"type":"array","description":"保留完整地点专名和分馆，如北京南站、上海博物馆(东馆)、上海虹桥机场；不能因 city 已填写而删去名称内的城市。去某明确地点买咖啡、吃饭、接人等只保留该地点，不新增门店或活动为一站。上海的博物馆才是类别检索。","items":{"type":"string"},"minItems":1,"maxItems":5},
             "location":{"type":"string","description":"车辆坐标 lon,lat；有定位时必填"},
             "city":{"type":"string","description":"只填写用户明确说出的城市，包括连在机场等地点名称前的城市。不要把车辆定位或最后已知参考城市填为明确城市；参考城市由服务端独立绑定。"},
             "district":{"type":"string","description":"用户明确指定的区县"},
             "reference":{"type":"string","description":"用户要求在其周边检索的参考地点，destinations 只放要找的类别"},
             "entrance":{"type":"string","description":"用户明确要求的入口或航站楼，例如 T2 或东门"},
             "constraints":{"type":"array","minItems":1,"maxItems":5,
               "description":"逐站对应 destinations，没有条件的站用空对象。这里只放明确的地点筛选条件，不能放到访目的：去广场买咖啡、去车站接人不产生任何条件。具体别名用 alias，地标特征用 feature。",
               "items":{"type":"object","additionalProperties":false,"properties":{
                 "brand":{"type":"string","maxLength":80,"description":"用户明确指定的品牌名"},
                 "category":{"type":"string","maxLength":80,"description":"用户明确要找的地图分类，如找咖啡店用咖啡厅；不能因去某广场喝咖啡而把广场限定为咖啡厅"},
                 "alias":{"type":"string","maxLength":80,"description":"用户说出的具体别名，须与地图登记的别名相符"},
                 "feature":{"type":"string","maxLength":80,"description":"用户明确要求地点具备的待查证特征，如有摩天轮、适合带孩子、快充、桩空闲；买咖啡、接人、送人等到访目的不属于特征"},
                 "openNow":{"type":"boolean","description":"用户明确要求当前营业时填 true"}}}},
             "chargingPlan":{"type":"object","additionalProperties":false,
               "description":"要求顺路且适配、到达保留电量或组合充电与休息时必填。单纯查附近充电站不用填。",
               "properties":{"mode":{"type":"string","enum":["along_route_compatible","arrival_soc","charge_and_rest"]},
                 "minimumArrivalSoc":{"type":"number","minimum":0,"maximum":100,"description":"用户明确说的到达时最低剩余电量百分数"},
                 "minimumRestMinutes":{"type":"integer","minimum":1,"description":"用户明确要求的最少休息分钟数，不能自行补值"},
                 "stopOrder":{"type":"string","enum":["charge_then_rest","rest_then_charge","combined"],"description":"组合补能时用户明确要求的充电和休息顺序；combined表示同站同时安排，不得自行推断"}},
               "required":["mode"]},
             "routePreviewPreference":{"type":"string","enum":["DEFAULT","AVOID_CONGESTION","PREFER_HIGHWAYS","AVOID_HIGHWAYS","LESS_TOLLS","FASTEST"],
               "description":"仅在单目的地只读查路线、时间、距离、比较或明确路线偏好时必填，无明确偏好填 DEFAULT；地点选择后显示路线预览"},
             "limit":{"type":"integer","minimum":1,"maximum":3}},
             "required":["destinations"]}
            """, ToolExecutionTraits.INDEPENDENT_QUERY);

}
