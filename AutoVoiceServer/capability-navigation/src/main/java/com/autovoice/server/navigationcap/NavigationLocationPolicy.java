package com.autovoice.server.navigationcap;

import com.autovoice.server.businesscatalog.context.RequestLocation;
import com.autovoice.server.contracts.SessionContext;

public final class NavigationLocationPolicy {
    private NavigationLocationPolicy() {}

    /** Position is model context, never an assertion of a fresh route origin. */
    public static String planningPolicy(SessionContext context) {
        RequestLocation location = RequestLocation.from(context);
        if (location == null) return "\n本次请求没有有效位置上下文，城市未知。不得沿用前次设备位置或猜测当前城市。用户明确城市优先。";
        long now = RequestLocation.now(context);
        String city = location.referenceCity(now);
        return "\n本次位置上下文：来源=" + location.source() + "，坐标系=" + location.coordinateSystem()
                + "，位置年龄毫秒=" + location.ageAt(now) + "，精度米="
                + (location.accuracyMeters() == null ? "未知" : location.accuracyMeters())
                + "，采集时间=" + location.capturedAtEpochMs() + "。反向地理编码城市=" + (city == null ? "未知" : city)
                + "。这是最后已知位置参考；用户明确指定的城市或目的地优先。不得把参考城市当作用户选择的目的地。"
                + "用户未指定城市时，可用反向地理编码参考城市查城市级地点或规划攻略，并明确说明是最后已知城市，不是当前附近。"
                + "resolve_navigation的city只填用户明确说出的城市，参考城市由服务端独立绑定，不要复制进city。"
                + (location.nearbyLocation(now) == null
                    ? "位置不可用于当前附近搜索，但参考城市已知时，用户找附近地点也应直接调用resolve_navigation做该城市的城市级查询，"
                        + "无需再询问是否使用已提供的参考城市；返回时明确只是最后已知城市，不承诺距离近或仍在该城市。参考城市也未知时询问用户。"
                    : "用户搜索附近地点时，直接调用resolve_navigation使用服务端绑定的新鲜GCJ02位置。即使反向地理编码城市未知，也无需询问城市。")
                + "缓存位置不能作为路线起点；精确路线仍需设备提供符合时效及精度要求的新起点。不得从坐标猜城市。";
    }
}
