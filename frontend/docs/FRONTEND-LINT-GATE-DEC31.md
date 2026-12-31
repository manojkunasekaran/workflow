# Frontend lint gate — initial review candidate remediation

Baseline exact clean product review candidate [3a668719](https://github.com/manojkunasekaran/workflow/commit/3a6687190178e339c33a8bb7b3226750762acdc1), [raw QA run 52899527783](https://github.com/manojkunasekaran/workflow/actions/runs/52899527783): 200 errors, 14 warnings, 214 total; inherited ordinary lint report-only. This is staged remediation, no release clearance, no lint config/threshold suppression and no merge/deploy.

## Current bounded remediation: public form

Public form completion previously redirected by assigning location during render and from submission, allowing duplicate navigation; old fetch or submit could update state after slug/test-mode change. Now keyed form session identity remounts before displaying/using prior session; asynchronous response commits only when the request/session remains current; stale submit responses cannot navigate; single post-commit navigation guarded per target. Preserve intentional configured absolute HTTP(S) and same-origin safe relative paths, reject control characters, malformed/implicit cross-origin references, credentials or executable URL schemes. Invalid target retains thank-you view. No runtime credential or actual provider request; tests mock only transport and navigation; actual route changes via MemoryRouter and real FormRenderer. No new endpoint/auth/session mechanism; tenant server scope/admission remains an independent release gate. Client guard is not a substitute for server validation. Pending separate trust boundary review: FormRenderer renders page.descriptionHtml directly; verify source sanitization and fix if not proven. Do not confuse with DOMPurify-sanitized completion customHtml. Other pending: server error text display, public form session/replay/authorization. No new external service or dependency.

## Lint backlog order

1. Actual render side effects, mutation and ref misuse: `react-hooks/purity`, `immutability`, `refs`. Prioritize settings credential/connector panels, studio task config, workflow editor. Identify whether real mutation or rule inference; ensure stable render identity and async generation guards. Keep intentional reset transitions with properly keyed sessions or explicit user events. Test stale route/tenant, closure, cancel/unmount, keyboard and actual UI interactions.
2. `react-hooks/rules-of-hooks` two findings in Insights likely misclassification: pure formatters named useCaseDisplayLabel/useCaseRowLabel, not actual hooks. Rename helpers consistently with caller/test inventory; do not disable. Other exhaustive-deps/preserve-manual-memoization findings need dependency and identity review, no blind addition/removal that creates infinite fetch or stale data.
3. `react-hooks/set-state-in-effect`: examine each actual external sync versus derived state; don’t hide state writes in timers/promises. Separate state transitions by event or keyed route; async subscriptions can update state from actual result, cancel stale generations. Tests for loading/error/retry, identifier/scope change, unmount and race.
4. `no-explicit-any`: 103 errors, largely test doubles but includes production API execution/result interfaces; review source boundaries first with unknown/narrow validated types and generic contracts, not broad type casts. Tests use reviewed fixture types. Avoid guessing backend shape.
5. `no-unused-vars`, `no-empty`: 45+3 errors; unused capture may indicate missing assertion, swallowed errors or forgotten handling. Review intent before remove. Empty catch blocks should have explicit behavior and test; no blanket ignore.
6. `react-refresh/only-export-components`: 12 fast-refresh module-inventory issues, mostly export boundaries. Move shared helpers/constants into dedicated modules while retaining exports/callers as necessary, not an actual production auth defect. Check tests/build.

## Exact initial backlog (by rule and relative frontend path)

| Rule | Errors | Warnings |
|---|---:|---:|
| @typescript-eslint/no-explicit-any | 103 | 0 |
| react-refresh/only-export-components | 12 | 0 |
| @typescript-eslint/no-unused-vars | 45 | 0 |
| react-hooks/purity | 1 | 0 |
| no-empty | 3 | 0 |
| react-hooks/set-state-in-effect | 27 | 0 |
| react-hooks/exhaustive-deps | 0 | 14 |
| react-hooks/immutability | 3 | 0 |
| react-hooks/rules-of-hooks | 2 | 0 |
| react-hooks/preserve-manual-memoization | 2 | 0 |
| react-hooks/refs | 2 | 0 |

### @typescript-eslint/no-explicit-any

- `src/api/__tests__/api.test.ts`: 4 errors, 0 warnings
- `src/api/executionApi.ts`: 3 errors, 0 warnings
- `src/features/executions/TaskExecutionDialog.tsx`: 1 errors, 0 warnings
- `src/features/executions/__tests__/human-task.spec.ts`: 8 errors, 0 warnings
- `src/features/executions/lib/__tests__/executionNodeStatus.test.ts`: 1 errors, 0 warnings
- `src/features/executions/lib/__tests__/humanTaskExecution.test.ts`: 2 errors, 0 warnings
- `src/features/settings/components/ConnectorConnectionPanel.tsx`: 2 errors, 0 warnings
- `src/features/workflow-studio/__tests__/agents-task.spec.ts`: 4 errors, 0 warnings
- `src/features/workflow-studio/__tests__/task-config.spec.ts`: 3 errors, 0 warnings
- `src/features/workflow-studio/__tests__/workflow-canvas-credentials.spec.ts`: 5 errors, 0 warnings
- `src/features/workflow-studio/lib/__tests__/workflowGraph.test.ts`: 48 errors, 0 warnings
- `src/features/workflow-studio/lib/branchFlow.ts`: 1 errors, 0 warnings
- `src/features/workflow-studio/store/__tests__/workflowStore.test.ts`: 12 errors, 0 warnings
- `src/features/workflow-studio/task-config/TaskTestPanel.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/__tests__/ConnectorTaskConfigPanel.test.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/__tests__/TaskFieldRenderer.test.tsx`: 2 errors, 0 warnings
- `src/features/workflow-studio/task-config/__tests__/fields.test.tsx`: 2 errors, 0 warnings
- `src/features/workflow-studio/task-type-schema/plugins/__tests__/neo4jTaskPlugin.test.ts`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-type-schema/plugins/connectorTaskPlugin.ts`: 1 errors, 0 warnings
- `src/features/workflow/__tests__/WorkflowJsonEditor.test.tsx`: 1 errors, 0 warnings

### react-refresh/only-export-components

- `src/components/theme-provider.tsx`: 1 errors, 0 warnings
- `src/components/ui/button.tsx`: 1 errors, 0 warnings
- `src/components/ui/sidebar.tsx`: 1 errors, 0 warnings
- `src/components/ui/status-badge.tsx`: 1 errors, 0 warnings
- `src/components/ui/tabs.tsx`: 1 errors, 0 warnings
- `src/features/settings/connectors/ConnectorPresetListToolbar.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/nodes/TaskOutputHandles.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/FormTriggerTab.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/McpTriggerTab.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/PollTriggerTab.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/ReceiveWebhookTab.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/SubscribeTriggerTab.tsx`: 1 errors, 0 warnings

### @typescript-eslint/no-unused-vars

- `src/components/ui/__tests__/dialog.test.tsx`: 1 errors, 0 warnings
- `src/components/ui/__tests__/hint.test.tsx`: 2 errors, 0 warnings
- `src/components/ui/__tests__/select.test.tsx`: 1 errors, 0 warnings
- `src/components/ui/__tests__/status-badge.test.tsx`: 1 errors, 0 warnings
- `src/components/ui/__tests__/tooltip.test.tsx`: 2 errors, 0 warnings
- `src/features/executions/ExecutionsList.tsx`: 1 errors, 0 warnings
- `src/features/executions/__tests__/human-task.spec.ts`: 2 errors, 0 warnings
- `src/features/integrations/IntegrationDetailPage.tsx`: 3 errors, 0 warnings
- `src/features/integrations/components/AddUseCaseDialog.tsx`: 2 errors, 0 warnings
- `src/features/integrations/components/CreateIntegrationDialog.tsx`: 1 errors, 0 warnings
- `src/features/integrations/components/EditIntegrationDialog.tsx`: 1 errors, 0 warnings
- `src/features/integrations/components/IntegrationList.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/AssignIntegrationDialog.tsx`: 3 errors, 0 warnings
- `src/features/workflow-studio/WorkflowStudioPage.tsx`: 2 errors, 0 warnings
- `src/features/workflow-studio/__tests__/canvas.spec.ts`: 1 errors, 0 warnings
- `src/features/workflow-studio/constants/taskNodeLayout.ts`: 3 errors, 0 warnings
- `src/features/workflow-studio/edges/studioEdgeTheme.ts`: 2 errors, 0 warnings
- `src/features/workflow-studio/lib/__tests__/variableExplorer.test.ts`: 4 errors, 0 warnings
- `src/features/workflow-studio/lib/branchChainPersistence.ts`: 1 errors, 0 warnings
- `src/features/workflow-studio/lib/joinWiring.ts`: 2 errors, 0 warnings
- `src/features/workflow-studio/lib/pluginWiringRuntime.ts`: 1 errors, 0 warnings
- `src/features/workflow-studio/nodes/__tests__/StudioNodeShell.test.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/__tests__/ConditionalBranchListField.test.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/__tests__/TaskFieldRenderer.test.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-type-schema/__tests__/plugins.test.ts`: 2 errors, 0 warnings
- `src/features/workflow-studio/task-type-schema/plugins/formTaskPlugin.ts`: 2 errors, 0 warnings
- `src/features/workflow-studio/task-type-schema/plugins/neo4jTaskPlugin.ts`: 1 errors, 0 warnings

### react-hooks/purity

- `src/components/ui/sidebar.tsx`: 1 errors, 0 warnings

### no-empty

- `src/features/admin/PlatformAdminPage.tsx`: 1 errors, 0 warnings
- `src/features/mcp/McpServerPage.tsx`: 1 errors, 0 warnings
- `src/features/settings/SettingsPage.tsx`: 1 errors, 0 warnings

### react-hooks/set-state-in-effect

- `src/features/admin/PlatformAdminPage.tsx`: 1 errors, 0 warnings
- `src/features/forms/PublicFormPage.tsx`: 1 errors, 0 warnings
- `src/features/forms/WorkflowFormSubmissionsPanel.tsx`: 1 errors, 0 warnings
- `src/features/integrations/IntegrationDetailPage.tsx`: 1 errors, 0 warnings
- `src/features/integrations/IntegrationsPage.tsx`: 1 errors, 0 warnings
- `src/features/integrations/components/AddUseCaseDialog.tsx`: 1 errors, 0 warnings
- `src/features/integrations/components/CreateIntegrationDialog.tsx`: 1 errors, 0 warnings
- `src/features/integrations/components/EditIntegrationDialog.tsx`: 1 errors, 0 warnings
- `src/features/integrations/components/UseCaseInsightsSheet.tsx`: 1 errors, 0 warnings
- `src/features/mcp/McpServerPage.tsx`: 1 errors, 0 warnings
- `src/features/settings/components/ConnectionsList.tsx`: 1 errors, 0 warnings
- `src/features/settings/components/ConnectorConnectionPanel.tsx`: 2 errors, 0 warnings
- `src/features/settings/components/CredentialDialog.tsx`: 1 errors, 0 warnings
- `src/features/settings/components/McpAuditLogSection.tsx`: 1 errors, 0 warnings
- `src/features/settings/connectors/ConnectorBuilderPage.tsx`: 1 errors, 0 warnings
- `src/features/settings/connectors/ConnectorOAuthPlatformCard.tsx`: 1 errors, 0 warnings
- `src/features/settings/connectors/EditConnectorGeneralDialog.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/AssignIntegrationDialog.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/TaskConfigDialog.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/WorkflowStudioPage.tsx`: 2 errors, 0 warnings
- `src/features/workflow-studio/task-config/ConnectionSelectField.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/McpRemoteToolNameField.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/McpToolsPickerField.tsx`: 2 errors, 0 warnings
- `src/features/workflow-studio/task-config/TriggerConfigDialog.tsx`: 1 errors, 0 warnings

### react-hooks/exhaustive-deps

- `src/features/forms/FormRenderer.tsx`: 0 errors, 1 warnings
- `src/features/integrations/IntegrationDetailPage.tsx`: 0 errors, 1 warnings
- `src/features/settings/components/ConnectorConnectionPanel.tsx`: 0 errors, 1 warnings
- `src/features/settings/components/CredentialsList.tsx`: 0 errors, 2 warnings
- `src/features/settings/connectors/ConnectorOAuthPlatformCard.tsx`: 0 errors, 1 warnings
- `src/features/workflow-studio/WorkflowCanvas.tsx`: 0 errors, 1 warnings
- `src/features/workflow-studio/WorkflowStudioPage.tsx`: 0 errors, 1 warnings
- `src/features/workflow-studio/task-config/ConnectionSelectField.tsx`: 0 errors, 1 warnings
- `src/features/workflow-studio/task-config/ExpressionEditor.tsx`: 0 errors, 4 warnings
- `src/features/workflow/WorkflowJsonEditor.tsx`: 0 errors, 1 warnings

### react-hooks/immutability

- `src/features/forms/PublicFormPage.tsx`: 1 errors, 0 warnings
- `src/features/settings/components/ConnectorConnectionPanel.tsx`: 1 errors, 0 warnings
- `src/features/workflow/WorkflowJsonEditor.tsx`: 1 errors, 0 warnings

### react-hooks/rules-of-hooks

- `src/features/integrations/components/IntegrationInsightsTab.tsx`: 1 errors, 0 warnings
- `src/features/integrations/components/UseCaseInsightsSheet.tsx`: 1 errors, 0 warnings

### react-hooks/preserve-manual-memoization

- `src/features/settings/connectors/ConnectorBuilder.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/McpToolsPickerField.tsx`: 1 errors, 0 warnings

### react-hooks/refs

- `src/features/workflow-studio/nodes/StudioNodeShell.tsx`: 1 errors, 0 warnings
- `src/features/workflow-studio/task-config/ConnectorTaskConfigPanel.tsx`: 1 errors, 0 warnings

Recompute exact lint counts after each isolated slice; new files must be clean. Run actual targeted lint and tests and full frontend build, typecheck, unit/browser gate; prior full integrated backend result separately valid only for unchanged backend. Do not claim release until lint debt and all other acceptance/security findings are cleared and required threshold policy is explicit.
