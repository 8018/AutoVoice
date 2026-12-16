export interface Skill {
  id: string;
  name: string;
  description: string;
  scope: 'llm' | 'chat';
  mcpUrl: string;
  authHeader: string;
  authValue: string; // 管理端视图为 "****"
  toolsJson: string;
  capabilities?: string[] | null;
  enabled: boolean;
  updatedAt: number;
}

export interface ToolInfo {
  name: string;
  description: string;
}

export interface CapabilityDescriptor {
  name: string;
  displayName: string;
  version: string;
  scope: Skill['scope'];
  toolName: string;
  requiredAll: string[];
  requiredAny: string[];
  optional: string[];
  alwaysDirect: boolean;
  legacySourceIds: string[];
}

export interface CapabilityBinding {
  sourceId: string;
  scope: Skill['scope'];
  capability: string;
  toolName: string;
  status: 'active' | 'missing_tools' | 'conflict' | 'disabled';
  missingTools: string[];
}

export interface CapabilityCatalog {
  capabilities: CapabilityDescriptor[];
  bindings: CapabilityBinding[];
  revisions: Record<string, number>;
}

export interface SkillDraft {
  id: string;
  name: string;
  description: string;
  scope: 'llm' | 'chat';
  mcpUrl: string;
  authHeader: string;
  authValue: string;
  toolsJson: string;
  capabilities?: string[] | null;
  enabled: boolean;
}
