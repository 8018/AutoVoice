import { STATUS_DOT_LABELS, statusTone } from "../lib/labels";
import type { TurnSummary } from "../lib/api";

const STAGES = [
  ["arbiter", "arbiterState"],
  ["execution", "executionState"],
  ["playback", "playbackState"],
] as const;

/** Three accessible stage dots: one each for arbiter / execution / playback. */
export default function StatusDots({ turn }: { turn: TurnSummary }) {
  return (
    <span className="status-dots" data-testid={`status-dots-${turn.turnId}`}>
      {STAGES.map(([stage, key]) => {
        const state = turn[key] ?? "absent";
        const tone = statusTone(stage, state);
        const label = `${STATUS_DOT_LABELS[stage]}：${state}`;
        return (
          <span
            key={stage}
            className={`status-dot tone-${tone}`}
            title={label}
            aria-label={label}
            role="img"
          >
            <span className="status-dot-letter" aria-hidden="true">
              {STATUS_DOT_LABELS[stage].slice(0, 1)}
            </span>
          </span>
        );
      })}
    </span>
  );
}
