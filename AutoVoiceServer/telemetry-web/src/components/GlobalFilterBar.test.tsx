import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { parseUrlFilters } from "../lib/filters";
import { toDatetimeLocal } from "../lib/format";
import { WINDOW } from "../test/fixtures";
import GlobalFilterBar from "./GlobalFilterBar";

const AVAILABLE = {
  devices: ["car-1", "car-2"],
  versions: ["1.5.0", "1.4.2"],
  flavors: ["open", "iflytek"],
};

describe("GlobalFilterBar", () => {
  it("updates presets and all selects through URL filter patches", () => {
    const update = vi.fn();
    const resetScope = vi.fn();
    render(
      <GlobalFilterBar
        filters={parseUrlFilters("")}
        window={WINDOW}
        update={update}
        resetScope={resetScope}
        available={AVAILABLE}
      />,
    );
    fireEvent.click(screen.getByRole("button", { name: "最近 1 小时" }));
    expect(update).toHaveBeenLastCalledWith({ range: "1h", from: null, to: null, cursor: "", turn: "" });
    fireEvent.change(screen.getByLabelText("渠道"), { target: { value: "open" } });
    expect(update).toHaveBeenLastCalledWith({ flavor: "open", cursor: "", turn: "" });
    fireEvent.change(screen.getByLabelText("版本"), { target: { value: "1.5.0" } });
    expect(update).toHaveBeenLastCalledWith({ version: "1.5.0", cursor: "", turn: "" });
    fireEvent.change(screen.getByLabelText("入口"), { target: { value: "wake" } });
    expect(update).toHaveBeenLastCalledWith({ entry: "wake", cursor: "", turn: "" });
    fireEvent.change(screen.getByLabelText("设备"), { target: { value: "car-1" } });
    expect(update).toHaveBeenLastCalledWith({ device: "car-1", cursor: "", turn: "" });
    fireEvent.change(screen.getByLabelText("业务域"), { target: { value: "vehicle" } });
    expect(update).toHaveBeenLastCalledWith({ domain: "vehicle", cursor: "", turn: "" });
    expect(screen.queryByRole("button", { name: "清除筛选" })).not.toBeInTheDocument();
    expect(resetScope).not.toHaveBeenCalled();
  });

  it("validates and applies a custom datetime-local window, then cancels the editor", async () => {
    const update = vi.fn();
    render(
      <GlobalFilterBar
        filters={parseUrlFilters("")}
        window={WINDOW}
        update={update}
        resetScope={vi.fn()}
        available={AVAILABLE}
      />,
    );
    fireEvent.click(screen.getByRole("button", { name: "自定义" }));
    const fromInput = screen.getByLabelText("自定义开始时间");
    const toInput = screen.getByLabelText("自定义结束时间");
    // datetime-local normalizes a zero-seconds value to minute precision.
    expect(fromInput).toHaveValue(toDatetimeLocal(WINDOW.from).slice(0, 16));
    expect(toInput).toHaveValue(toDatetimeLocal(WINDOW.to).slice(0, 16));

    fireEvent.change(fromInput, { target: { value: toDatetimeLocal(WINDOW.to) } });
    fireEvent.change(toInput, { target: { value: toDatetimeLocal(WINDOW.from) } });
    fireEvent.click(screen.getByRole("button", { name: "应用范围" }));
    expect(screen.getByRole("alert")).toHaveTextContent("结束时间必须晚于开始时间");
    expect(update).not.toHaveBeenCalled();

    fireEvent.change(fromInput, {
      target: { value: toDatetimeLocal(WINDOW.from - 9 * 24 * 60 * 60 * 1000) },
    });
    fireEvent.change(toInput, { target: { value: toDatetimeLocal(WINDOW.to) } });
    fireEvent.click(screen.getByRole("button", { name: "应用范围" }));
    expect(screen.getByRole("alert")).toHaveTextContent("跨度最多 7 天");
    expect(update).not.toHaveBeenCalled();

    fireEvent.change(fromInput, { target: { value: toDatetimeLocal(WINDOW.from) } });
    fireEvent.click(screen.getByRole("button", { name: "应用范围" }));
    expect(update).toHaveBeenLastCalledWith({
      range: "custom",
      from: WINDOW.from,
      to: WINDOW.to,
      cursor: "",
      turn: "",
    });
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());

    fireEvent.click(screen.getByRole("button", { name: "取消" }));
    expect(screen.queryByLabelText("自定义开始时间")).not.toBeInTheDocument();
  });

  it("opens an active custom window, converts it back to 24h and exposes scope reset", () => {
    const update = vi.fn();
    const resetScope = vi.fn();
    const filters = parseUrlFilters(
      `?flavor=open&range=custom&from=${WINDOW.from}&to=${WINDOW.to}`,
    );
    render(
      <GlobalFilterBar
        filters={filters}
        window={WINDOW}
        update={update}
        resetScope={resetScope}
        available={AVAILABLE}
      />,
    );
    expect(screen.getByLabelText("自定义开始时间")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /改用最近 24 小时/ }));
    expect(update).toHaveBeenLastCalledWith({ range: "24h", from: null, to: null, cursor: "", turn: "" });
    fireEvent.click(screen.getByRole("button", { name: "清除筛选" }));
    expect(resetScope).toHaveBeenCalledTimes(1);
  });
});
