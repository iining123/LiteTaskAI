/** Output renderer registry matching agents.yaml; unknown names use the generic renderer. */

import type { ComponentType } from "react";
import type { Issue } from "../../../api/issueApi";
import type { Citation } from "../types";

import GenericOutput from "./GenericOutput";
import RiskCards from "./RiskCards";

/** View context for display-only enrichment; does not change Agent output schemas. */
export interface OutputRendererProps {
  output: Record<string, unknown>;
  projectId?: string;
  loadedTasks?: readonly LoadedTask[];
  /** Request sources for link resolution, not task-name lookup. */
  citations?: readonly Citation[];
}
export type LoadedTask = Pick<Issue, "id" | "projectId" | "title">;
type OutputRenderer = ComponentType<OutputRendererProps>;

const renderers: Record<string, OutputRenderer> = {
  generic: GenericOutput,
  risk_cards: RiskCards,
};

export function getRenderer(name: string): OutputRenderer {
  return renderers[name] ?? GenericOutput;
}
