package com.autovoice.server.contracts;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 槽位值，与 shared/contracts/intent.schema.json 的 slots 内嵌对象对齐。
 *
 * <p>序列化形状：{@code {"type":"number","value":24.0}}，unit 为空时不输出。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SlotValue(String type, Object value, String unit) {
    public SlotValue {
        // intent.schema.json allows scalar slot values only. Number also has mutable implementations.
        if (!(value instanceof String || value instanceof Boolean || value instanceof Byte
                || value instanceof Short || value instanceof Integer || value instanceof Long
                || value instanceof Float || value instanceof Double || (value != null && (value.getClass() == java.math.BigDecimal.class
                || value.getClass() == java.math.BigInteger.class)))) throw new IllegalArgumentException("non-scalar slot value");
    }

    public static SlotValue number(double v) {
        return new SlotValue("number", v, null);
    }

    public static SlotValue enumValue(String v) {
        return new SlotValue("enum", v, null);
    }

    public static SlotValue stringValue(String v) {
        return new SlotValue("string", v, null);
    }

    public static SlotValue bool(boolean v) {
        return new SlotValue("boolean", v, null);
    }

    /** 返回带 unit 的副本（unit 为空则返回 this）。 */
    public SlotValue withUnit(String unit) {
        if (unit == null || unit.equals(this.unit)) {
            return this;
        }
        return new SlotValue(type, value, unit);
    }
}
