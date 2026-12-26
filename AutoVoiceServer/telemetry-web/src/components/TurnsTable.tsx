import type { TurnSummary } from "../lib/api";
import { formatDateTime, formatMs } from "../lib/format";
import {
  FAILURE_LABELS,
  ROUTE_LABELS,
  labelDomain,
  labelEntry,
  labelFlavor,
} from "../lib/labels";
import StatusDots from "./StatusDots";

interface Props {
  items: TurnSummary[];
  onSelectTurn: (turnId: string) => void;
}

export default function TurnsTable({ items, onSelectTurn }: Props) {
  return (
    <div className="table-wrap">
      <table className="data-table turns-table" aria-label="遥测轮次列表">
        <thead>
          <tr>
            <th>时间 / turnId</th>
            <th>入口</th>
            <th>设备 / 渠道 / 版本</th>
            <th>识别摘要</th>
            <th>回答文本</th>
            <th>业务域 / 动作</th>
            <th>最终路由</th>
            <th>仲裁 / 执行 / 播放</th>
            <th className="num">TTFR</th>
            <th className="num">TTFA</th>
            <th>失败</th>
          </tr>
        </thead>
        <tbody>
          {items.map((turn) => {
            const summary = turn.asrCloud || turn.asrLocal;
            const failure = turn.primaryFailure ?? "none";
            const route = turn.finalRoute ?? "absent";
            const open = () => onSelectTurn(turn.turnId);
            return (
              <tr
                key={turn.turnId}
                className="clickable-row turn-row"
                data-turn-id={turn.turnId}
                onClick={open}
              >
                <td className="nowrap">
                  <button
                    type="button"
                    className="linkish time-link"
                    aria-label={`查看轮次 ${turn.turnId}`}
                    onClick={(event) => {
                      event.stopPropagation();
                      open();
                    }}
                  >
                    {formatDateTime(turn.startEpochMs)}
                  </button>
                  <div className="cell-sub mono">{turn.turnId}</div>
                </td>
                <td className="nowrap">
                  <span className="pill pill-muted">{labelEntry(turn.entryType)}</span>
                </td>
                <td className="nowrap">
                  <div className="cell-main">
                    {turn.deviceId || "—"}
                    {turn.deviceModel ? <span className="muted"> · {turn.deviceModel}</span> : null}
                  </div>
                  <div className="cell-sub">
                    {labelFlavor(turn.appFlavor)} · {turn.appVersion || "版本未知"}
                  </div>
                </td>
                <td className="transcript-cell">
                  <div className="transcript" title={summary ?? undefined}>
                    {summary
                      ? summary === "[redacted]"
                        ? "已脱敏"
                        : summary
                      : "（识别为空）"}
                  </div>
                  <div className="cell-flags">
                    {turn.hasLateEvent ? <span className="mini-flag mini-flag-warn">迟到</span> : null}
                    {turn.hasBadPayload ? <span className="mini-flag mini-flag-warn">坏载荷</span> : null}
                    {turn.hasConflict ? <span className="mini-flag mini-flag-warn">冲突</span> : null}
                    {turn.latencyState === "invalid" ? (
                      <span className="mini-flag mini-flag-bad">延迟非法</span>
                    ) : null}
                  </div>
                </td>
                <td className="transcript-cell">
                  <div className="transcript" title={turn.replyText ?? undefined}>
                    {turn.replyText
                      ? turn.replyText === "[redacted]"
                        ? "已脱敏"
                        : turn.replyText
                      : "（无回答）"}
                  </div>
                </td>
                <td className="nowrap">
                  <div className="cell-main">{labelDomain(turn.domain)}</div>
                  <div className="cell-sub mono">{turn.operationId || "—"}</div>
                </td>
                <td className="nowrap">
                  <span className={`route-text route-${route}`}>{ROUTE_LABELS[route] ?? route}</span>
                </td>
                <td className="nowrap">
                  <StatusDots turn={turn} />
                </td>
                <td
                  className={`num mono nowrap${
                    turn.ttfrMs != null && turn.ttfrMs >= 800 ? " tone-warn-text" : ""
                  }`}
                >
                  {formatMs(turn.ttfrMs)}
                </td>
                <td className="num mono nowrap">{formatMs(turn.ttfaMs)}</td>
                <td className="nowrap">
                  {failure !== "none" ? (
                    <span className="pill pill-error">{FAILURE_LABELS[failure] ?? failure}</span>
                  ) : (
                    <span className="muted">—</span>
                  )}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
