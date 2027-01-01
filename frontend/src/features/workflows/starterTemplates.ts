import {
    SAMPLE_ARRAY_ITERATOR_WORKFLOW,
    SAMPLE_DATA_TRANSFORM_WORKFLOW,
    SAMPLE_HTTP_CONDITIONAL_WORKFLOW,
} from '@/features/workflow/sampleWorkflows';
import type { VariableType, VariableValue, WorkflowDefinition, WorkflowTask } from '@/types/api';

export interface StarterTemplate {
    id: string;
    name: string;
    description: string;
    category: 'API & Routing' | 'Batching' | 'Human-in-the-Loop' | 'Data Transform';
    taskCount: number;
    tags: string[];
    definition: WorkflowDefinition;
}

interface RawSampleWorkflow {
    name: string;
    tasks: Array<{
        taskId: string;
        type: string;
        parameters: Record<string, unknown>;
    }>;
    variables?: Record<string, { type: string; value?: unknown }>;
}

function toWorkflowDefinition(sample: RawSampleWorkflow, nameOverride?: string): WorkflowDefinition {
    const variables: Record<string, VariableValue> = {};
    if (sample.variables) {
        for (const [key, val] of Object.entries(sample.variables)) {
            variables[key] = {
                name: key,
                type: val.type.toLowerCase() as VariableType,
                value: val.value,
            };
        }
    }

    return {
        name: nameOverride ?? sample.name,
        tasks: sample.tasks as unknown as WorkflowTask[],
        ...(Object.keys(variables).length > 0 ? { variables } : {}),
    };
}

const HUMAN_APPROVAL_DEFINITION: WorkflowDefinition = {
    name: 'Human Approval Gate',
    tasks: [
        {
            taskId: 'fetch_request',
            type: 'HTTP_TASK',
            parameters: {
                type: 'HTTP_TASK',
                url: 'https://jsonplaceholder.typicode.com/posts/1',
                method: 'GET',
                headers: {
                    'Content-Type': 'application/json',
                },
            },
        },
        {
            taskId: 'manager_approval',
            type: 'HUMAN_TASK',
            parameters: {
                type: 'HUMAN_TASK',
                title: 'Approve Request',
                description: 'Review the fetched request details and choose Approve or Reject.',
                assignee: '',
                actions: [
                    { id: 'approve', label: 'Approve', outcome: 'APPROVED', nextTaskId: '' },
                    { id: 'reject', label: 'Reject', outcome: 'REJECTED', nextTaskId: '' },
                ],
                approvedNextTaskId: 'notify_approved',
                rejectedNextTaskId: null,
            },
        },
        {
            taskId: 'notify_approved',
            type: 'HTTP_TASK',
            parameters: {
                type: 'HTTP_TASK',
                url: 'https://jsonplaceholder.typicode.com/posts',
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json',
                },
                body: {
                    status: 'approved',
                    title: '{{$tasks.fetch_request.body.title}}',
                },
            },
        },
    ],
};

export const STARTER_TEMPLATES: StarterTemplate[] = [
    {
        id: 'http-conditional',
        name: 'API Fetch & Conditional Branch',
        description:
            'Fetch user data from an API, evaluate the response status, and conditionally create a follow-up resource.',
        category: 'API & Routing',
        taskCount: SAMPLE_HTTP_CONDITIONAL_WORKFLOW.tasks.length,
        tags: ['HTTP', 'Conditional', 'Variables'],
        definition: toWorkflowDefinition(
            SAMPLE_HTTP_CONDITIONAL_WORKFLOW,
            'API Fetch & Conditional Branch',
        ),
    },
    {
        id: 'array-iterator',
        name: 'Batch Array Iterator',
        description:
            'Loop over a list of IDs and execute an HTTP request for each item using loop context variables.',
        category: 'Batching',
        taskCount: SAMPLE_ARRAY_ITERATOR_WORKFLOW.tasks.length,
        tags: ['Iterator', 'HTTP', 'Batch'],
        definition: toWorkflowDefinition(
            SAMPLE_ARRAY_ITERATOR_WORKFLOW,
            'Batch Array Iterator',
        ),
    },
    {
        id: 'human-approval',
        name: 'Human Approval Gate',
        description:
            'Pause workflow execution for a reviewer to approve or reject, then continue with the approved branch.',
        category: 'Human-in-the-Loop',
        taskCount: HUMAN_APPROVAL_DEFINITION.tasks.length,
        tags: ['Human Task', 'HTTP', 'Approval'],
        definition: HUMAN_APPROVAL_DEFINITION,
    },
    {
        id: 'data-transform',
        name: 'API + JSONPath Data Transform',
        description:
            'Fetch a JSON payload from an API and extract fields with a zero-code JSONPath expression.',
        category: 'Data Transform',
        taskCount: SAMPLE_DATA_TRANSFORM_WORKFLOW.tasks.length,
        tags: ['HTTP', 'JSONPath', 'Transform'],
        definition: toWorkflowDefinition(
            SAMPLE_DATA_TRANSFORM_WORKFLOW,
            'API + JSONPath Data Transform',
        ),
    },
];
