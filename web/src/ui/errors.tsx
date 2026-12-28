import { ApiError } from "../api/client";
import { Callout } from "./primitives";

export function errorText(error: unknown): string {
  if (error instanceof ApiError) return error.message;
  if (error instanceof Error) return error.message;
  return "Something went wrong.";
}

/** Field-level messages from a 400 VALIDATION_FAILED problem, keyed by field name. */
export function fieldErrors(error: unknown): Record<string, string> {
  if (!(error instanceof ApiError)) return {};
  const out: Record<string, string> = {};
  for (const f of error.problem.fieldErrors) {
    if (!out[f.field]) out[f.field] = f.message;
  }
  return out;
}

export function ProblemCallout({ error, title }: { error: unknown; title?: string }) {
  if (!error) return null;
  const api = error instanceof ApiError ? error : null;
  return (
    <Callout tone="bad" title={title ?? errorText(error)}>
      {title ? errorText(error) + " " : ""}
      {api && (
        <span className="xs muted">
          <span className="mono">{api.code}</span>
          {api.problem.requestId && (
            <>
              {" · request "}
              <span className="mono">{api.problem.requestId}</span>
            </>
          )}
        </span>
      )}
    </Callout>
  );
}
