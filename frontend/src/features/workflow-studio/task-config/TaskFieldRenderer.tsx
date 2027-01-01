import { Trash2 } from 'lucide-react';
import { BranchListField } from '@/features/workflow-studio/task-config/BranchListField';
import { InboundListField } from '@/features/workflow-studio/task-config/InboundListField';
import { ConditionalBranchListField } from '@/features/workflow-studio/task-config/ConditionalBranchListField';
import { HumanActionListField } from '@/features/workflow-studio/task-config/HumanActionListField';
import { FormSchemaBuilder } from '@/features/forms/builder/FormSchemaBuilder';
import { Label } from '@/components/ui/label';
import { WaitDurationField } from '@/features/workflow-studio/task-config/WaitDurationField';
import { ToolsListField } from '@/features/workflow-studio/task-config/ToolsListField';
import { McpToolsPickerField } from '@/features/workflow-studio/task-config/McpToolsPickerField';
import { McpRemoteToolNameField } from '@/features/workflow-studio/task-config/McpRemoteToolNameField';
import { isMcpTool, isTaskTool, parseAgentTools } from '@/features/workflow-studio/task-config/agentToolUtils';
import { TaskRefField } from '@/features/workflow-studio/task-config/TaskRefField';
import { ConnectionSelectField } from '@/features/workflow-studio/task-config/ConnectionSelectField';
import { VariableInput } from '@/features/workflow-studio/task-config/VariableInput';
import { filterTaskPickCandidates, taskLabelById } from '@/features/workflow-studio/task-config/taskRefUtils';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { SimpleSelect } from '@/components/ui/select';
import { CHECKSUM_ALGORITHM_ERROR, isSupportedChecksumAlgorithm } from '@/features/workflow-studio/task-type-schema/plugins/shared';
import { Textarea } from '@/components/ui/textarea';
import type { TaskFieldSchema, TaskParameterErrors } from '@/features/workflow-studio/task-type-schema/types';
import { useTaskConfigContext } from '@/features/workflow-studio/task-config/TaskConfigContext';
import {
    keyValueToRows,
    readFieldValue,
    rowsToKeyValue,
    writeFieldValue,
} from '@/features/workflow-studio/task-type-schema/utils';
import {
    STUDIO_GHOST_DESTRUCTIVE_CLASS,
    STUDIO_TEXT_LINK_INLINE_CLASS,
} from '@/features/workflow-studio/constants/studioUi';
import { cn } from '@/lib/utils';

interface TaskFieldRendererProps {
    field: TaskFieldSchema;
    parameters: Record<string, unknown>;
    onChange: (parameters: Record<string, unknown>) => void;
    error?: string;
    fieldErrors?: TaskParameterErrors;
    readOnly?: boolean;
}

function formatReadOnlyFieldValue(field: TaskFieldSchema, value: unknown): string {
    if (value === undefined || value === null || value === '') {
        return '—';
    }
    if (field.type === 'select' || field.type === 'segmented') {
        const str = String(value);
        const option = field.options?.find((item) => item.value === str);
        return option?.label ?? str;
    }
    if (typeof value === 'object') {
        try {
            return JSON.stringify(value, null, 2);
        } catch {
            return String(value);
        }
    }
    return String(value);
}

export function TaskFieldRenderer({
    field,
    parameters,
    onChange,
    error,
    fieldErrors = {},
    readOnly = false,
}: TaskFieldRendererProps) {
    const { workflowTasks, currentTaskId } = useTaskConfigContext();
    const value = readFieldValue(parameters, field.key);

    if (field.hideIf?.(parameters)) {
        return null;
    }

    // CALCULATE_HASH uses a closed algorithm selector, not an arbitrary expression editor.
    if (field.key === 'expression' && field.type === 'textarea' && parameters.operation === 'CALCULATE_HASH') {
        const supported = isSupportedChecksumAlgorithm(value);
        return (
            <div className="space-y-1.5">
                <label className="text-xs font-medium text-foreground" htmlFor={field.key}>Hash algorithm</label>
                {readOnly ? (
                    <div className="rounded-md border border-border bg-muted/30 px-3 py-2 text-xs text-foreground">
                        {supported ? 'SHA-256' : 'Unsupported algorithm'}
                    </div>
                ) : (
                    <SimpleSelect
                        id={field.key}
                        value={supported ? 'SHA-256' : ''}
                        options={[{ value: 'SHA-256', label: 'SHA-256' }]}
                        onValueChange={(next) => {
                            if (next === 'SHA-256') onChange(writeFieldValue(parameters, field.key, next));
                        }}
                        placeholder="Select SHA-256"
                    />
                )}
                <p className="text-[11px] text-muted-foreground">
                    SHA-256 is the only supported checksum algorithm.
                </p>
                {!supported && (
                    <>
                        <p role="alert" className="text-xs text-destructive">{CHECKSUM_ALGORITHM_ERROR}</p>
                        {!readOnly && (
                            <Button type="button" variant="outline" size="sm"
                                onClick={() => onChange(writeFieldValue(parameters, field.key, 'SHA-256'))}>
                                Use SHA-256
                            </Button>
                        )}
                    </>
                )}
                {supported && error && <p role="alert" className="text-xs text-destructive">{error}</p>}
            </div>
        );
    }

    if (readOnly && field.type !== 'wiredRef') {
        return (
            <div className="space-y-1.5">
                <label className="text-xs font-medium text-foreground">{field.label}</label>
                <div className="rounded-md border border-border bg-muted/30 px-3 py-2 text-xs text-foreground whitespace-pre-wrap">
                    {formatReadOnlyFieldValue(field, value)}
                </div>
                {field.description ? (
                    <p className="text-[11px] text-muted-foreground">{field.description}</p>
                ) : null}
            </div>
        );
    }

    const update = (nextValue: unknown) => {
        onChange(writeFieldValue(parameters, field.key, nextValue));
    };

    const label = (
        <label className="text-xs font-medium text-foreground" htmlFor={field.key}>
            {field.label}
        </label>
    );

    if (field.type === 'segmented' && field.options) {
        const current = String(value ?? field.defaultValue ?? '');
        return (
            <div className="space-y-1.5">
                {label}
                <div className="flex rounded-md bg-muted p-1" role="group" aria-label={field.label}>
                    {field.options.map((option) => (
                        <button key={option.value} data-testid={`task-field-${field.key}-${option.value}`}
                            type="button"
                            onClick={() => update(option.value)}
                            className={cn(
                                'flex-1 rounded-sm py-1 text-xs font-semibold transition-colors',
                                current === option.value
                                    ? 'bg-background text-foreground shadow-[0_1px_3px_rgba(0,0,0,0.1),0_1px_2px_rgba(0,0,0,0.06)] border border-border/50'
                                    : 'text-muted-foreground hover:text-foreground',
                            )}
                        >
                            {option.label}
                        </button>
                    ))}
                </div>
                {field.description && (
                    <p className="text-[11px] text-muted-foreground">{field.description}</p>
                )}
                {error && <p className="text-xs text-destructive">{error}</p>}
            </div>
        );
    }

    if (field.type === 'select' && field.options) {
        const current = String(value ?? field.defaultValue ?? '');
        const selectedOption = field.options.find((option) => option.value === current);
        return (
            <div className="space-y-1.5">
                {label}
                <SimpleSelect data-testid={`task-field-${field.key}`} id={field.key}
                    value={current}
                    onValueChange={(next) => update(next)}
                    options={field.options.map((option) => ({
                        value: option.value,
                        label: option.label,
                    }))}
                    placeholder="Select…"
                />
                {(selectedOption?.description || field.description) && (
                    <p className="text-[11px] text-muted-foreground">
                        {selectedOption?.description ?? field.description}
                    </p>
                )}
                {error && <p className="text-xs text-destructive">{error}</p>}
            </div>
        );
    }

    if (field.type === 'waitDuration') {
        return (
            <WaitDurationField data-testid={`task-field-${field.key}`} id={field.key}
                label={label}
                valueMs={value}
                onChange={(durationMs) => update(durationMs)}
                error={error}
            />
        );
    }

    if (field.type === 'credential') {
        return (
            <ConnectionSelectField
                id={field.key}
                label={field.label}
                value={value as string | undefined}
                onChange={(val) => update(val)}
                error={error}
                description={field.description}
                filterTypes={field.filterTypes}
                credentialPolicy={field.credentialPolicy}
                required={field.required}
            />
        );
    }

    if (field.type === 'inboundList') {
        return (
            <InboundListField
                label={field.label}
                description={field.description}
                inboundTaskIds={parameters.inboundTaskIds}
            />
        );
    }

    if (field.type === 'wiredRef') {
        const wired = String(value ?? '').trim();
        const wiredLabel = wired ? taskLabelById(workflowTasks, wired) : '';
        return (
            <div className="space-y-1.5">
                {label}
                <p
                    className={
                        wired
                            ? 'rounded-md border border-info/30 bg-info-muted px-3 py-2 text-xs text-info'
                            : 'rounded-md border border-dashed border-border bg-muted/40 px-3 py-2 text-xs text-muted-foreground'
                    }
                >
                    {wired
                        ? `Connected to “${wiredLabel}” — add more steps with + on the canvas`
                        : (field.description ??
                          'Not connected yet — wire from an output handle on the canvas')}
                </p>
                {field.description && (
                    <p className="text-[11px] text-muted-foreground">{field.description}</p>
                )}
                {error && <p className="text-xs text-destructive">{error}</p>}
            </div>
        );
    }

    if (field.type === 'taskRef') {
        const current = String(value ?? '');
        const candidates = filterTaskPickCandidates(workflowTasks, {
            filterTypes: field.filterTypes,
            excludeTaskIds: field.excludeSelf && currentTaskId ? [currentTaskId] : [],
        });

        return (
            <TaskRefField data-testid={`task-field-${field.key}`} id={field.key}
                label={field.label}
                value={current}
                onChange={(taskId) => update(taskId)}
                candidates={candidates}
                required={field.required}
                description={field.description}
                error={error}
                emptyOptionLabel="— None —"
            />
        );
    }

    if (field.type === 'branchList') {
        return (
            <BranchListField
                fieldKey={field.key}
                label={field.label}
                description={field.description}
                value={value}
                onChange={(branches) => update(branches)}
                errors={fieldErrors}
            />
        );
    }

    if (field.type === 'toolsList') {
        const allTools = parseAgentTools(parameters.tools);
        const taskTools = allTools.filter(isTaskTool);
        const mcpTools = allTools.filter(isMcpTool);
        return (
            <ToolsListField
                fieldKey={field.key}
                label={field.label}
                description={field.description}
                value={taskTools}
                onChange={(updated) => {
                    const updatedTaskTools = parseAgentTools(updated).filter(isTaskTool);
                    onChange(writeFieldValue(parameters, 'tools', [...updatedTaskTools, ...mcpTools]));
                }}
                errors={fieldErrors}
            />
        );
    }

    if (field.type === 'mcpToolsPicker') {
        return (
            <McpToolsPickerField
                label={field.label}
                description={field.description}
                value={parameters.tools}
                onChange={(tools) => onChange(writeFieldValue(parameters, 'tools', tools))}
                errors={fieldErrors}
            />
        );
    }

    if (field.type === 'mcpRemoteToolName') {
        return (
            <McpRemoteToolNameField
                id={field.key}
                label={label}
                credentialId={String(parameters.credentialId ?? '').trim() || undefined}
                value={String(value ?? '')}
                onChange={(next) => update(next)}
                error={error}
                description={field.description}
            />
        );
    }

    if (field.type === 'conditionalBranchList') {
        return (
            <ConditionalBranchListField
                fieldKey={field.key}
                label={field.label}
                description={field.description}
                value={value}
                onChange={(branches) => update(branches)}
                errors={fieldErrors}
            />
        );
    }

    if (field.type === 'formSchema') {
        return (
            <div className="space-y-2">
                {field.label ? <Label>{field.label}</Label> : null}
                {field.description ? <p className="text-xs text-muted-foreground">{field.description}</p> : null}
                <FormSchemaBuilder value={value} onChange={(schema) => update(schema)} />
                {error ? <p className="text-xs text-destructive">{error}</p> : null}
            </div>
        );
    }

    if (field.type === 'humanActionList') {
        return (
            <HumanActionListField
                fieldKey={field.key}
                label={field.label}
                description={field.description}
                value={value}
                onChange={(actions) => update(actions)}
                errors={fieldErrors}
            />
        );
    }

    if (field.type === 'textarea') {
        return (
            <VariableInput
                fieldKey={field.key}
                label={field.label}
                value={value}
                onChange={(next) => update(next)}
                placeholder={field.placeholder}
                mono={field.mono}
                rows={field.rows ?? 4}
                multiline
                error={error}
                description={field.description}
            >
                <Textarea data-testid={`task-field-${field.key}`} id={field.key}
                    value={String(value ?? '')}
                    onChange={(e) => update(e.target.value)}
                    placeholder={field.placeholder}
                    rows={field.rows ?? 4}
                    className={cn('resize-y text-sm', field.mono && 'font-mono text-xs')}
                />
            </VariableInput>
        );
    }

    if (field.type === 'number') {
        return (
            <VariableInput
                fieldKey={field.key}
                label={field.label}
                value={value}
                onChange={(next) => {
                    const num = Number(next);
                    update(Number.isNaN(num) ? next : num);
                }}
                placeholder={field.placeholder ?? '0'}
                mono
                error={error}
                description={field.description}
            >
                <Input data-testid={`task-field-${field.key}`} id={field.key}
                    type="number"
                    min={field.min}
                    value={value === undefined || value === null ? '' : String(value)}
                    onChange={(e) => {
                        const raw = e.target.value;
                        if (raw === '') {
                            update(undefined);
                            return;
                        }
                        const num = Number(raw);
                        update(Number.isNaN(num) ? raw : num);
                    }}
                    placeholder={field.placeholder}
                />
            </VariableInput>
        );
    }

    if (field.type === 'keyValue') {
        const rows = keyValueToRows(value);
        return (
            <div className="space-y-3">
                <div className="flex items-center justify-between">
                    {label}
                    <button
                        type="button"
                        onClick={() => update(rowsToKeyValue([...rows, { key: '', value: '' }]))}
                        className={STUDIO_TEXT_LINK_INLINE_CLASS}
                    >
                        + Add row
                    </button>
                </div>
                <div className="space-y-2">
                    {rows.map((row, index) => (
                        <div key={index} className="flex gap-2">
                            <Input
                                value={row.key}
                                onChange={(e) => {
                                    const next = [...rows];
                                    next[index] = { ...row, key: e.target.value };
                                    update(rowsToKeyValue(next));
                                }}
                                placeholder="Key"
                                className="font-mono text-sm"
                            />
                            <Input
                                value={row.value}
                                onChange={(e) => {
                                    const next = [...rows];
                                    next[index] = { ...row, value: e.target.value };
                                    update(rowsToKeyValue(next));
                                }}
                                placeholder="Value"
                                className="font-mono text-sm"
                            />
                            <Button
                                type="button"
                                variant="ghost"
                                size="icon"
                                className={cn('shrink-0', STUDIO_GHOST_DESTRUCTIVE_CLASS)}
                                onClick={() => update(rowsToKeyValue(rows.filter((_, i) => i !== index)))}
                                aria-label="Remove row"
                            >
                                <Trash2 className="h-4 w-4" />
                            </Button>
                        </div>
                    ))}
                </div>
                {error && <p className="text-xs text-destructive">{error}</p>}
            </div>
        );
    }

    if (field.type === 'password') {
        return (
            <VariableInput
                fieldKey={field.key}
                label={field.label}
                value={value}
                onChange={(next) => update(next)}
                placeholder={field.placeholder}
                error={error}
                description={field.description}
            >
                <Input
                    data-testid={`task-field-${field.key}`}
                    id={field.key}
                    type="password"
                    autoComplete="off"
                    value={String(value ?? '')}
                    onChange={(e) => update(e.target.value)}
                    placeholder={field.placeholder}
                    className="text-sm font-mono"
                />
            </VariableInput>
        );
    }

    if (field.type === 'json') {
        const jsonText =
            typeof value === 'string' ? value : JSON.stringify(value ?? field.defaultValue ?? null, null, 2);
        return (
            <VariableInput
                fieldKey={field.key}
                label={field.label}
                value={jsonText}
                onChange={(next) => update(next)}
                placeholder='{"key": "value"}'
                mono
                rows={6}
                multiline
                error={error}
                description={field.description}
            >
                <Textarea data-testid={`task-field-${field.key}`} id={field.key}
                    value={jsonText}
                    onChange={(e) => update(e.target.value)}
                    className="min-h-[160px] resize-y font-mono text-xs"
                />
            </VariableInput>
        );
    }

    // Default: 'text' type — wrapped with VariableInput
    return (
        <VariableInput
            fieldKey={field.key}
            label={field.label}
            value={value}
            onChange={(next) => update(next)}
            placeholder={field.placeholder}
            mono={field.mono}
            error={error}
            description={field.description}
        >
            <Input data-testid={`task-field-${field.key}`} id={field.key}
                value={String(value ?? '')}
                onChange={(e) => update(e.target.value)}
                placeholder={field.placeholder}
                className={cn('text-sm', field.mono && 'font-mono')}
            />
        </VariableInput>
    );
}

export type { TaskParameterErrors };

