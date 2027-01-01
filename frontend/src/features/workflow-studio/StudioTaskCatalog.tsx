import { ChevronRight, GripVertical, Search, X } from 'lucide-react';
import { Hint } from '@/components/ui/hint';
import { STUDIO_TASK_DRAG_MIME } from '@/features/workflow-studio/constants/studioDrag';
import { TASK_PALETTE, type StudioTaskType } from '@/features/workflow-studio/constants/taskPalette';
import { cn } from '@/lib/utils';
import { useState, useEffect, useId, useLayoutEffect, useRef, type DragEvent, type ReactNode } from 'react';
import { connectorApi, type ConnectorManifest } from '@/api/connectorApi';
import { Button } from '@/components/ui/button';
import { ErrorBanner } from '@/components/ui/error-banner';

interface StudioTaskCatalogProps {
    open: boolean;
    onOpenChange: (open: boolean) => void;
    /** Opens catalog from sidebar tab — browse/drag only, not wired add-from-+. */
    onBrowseOpen?: () => void;
    /** When set (e.g. after + on handle), click adds wired task and opens config. */
    onSelectType?: (type: StudioTaskType, keyboardActivated: boolean) => void;
    disabled?: boolean;
    /** When set, only these task types are shown (e.g. Join-only from BRANCH Join handle). */
    allowedTypes?: StudioTaskType[];
}

type ConnectorState =
    | { status: 'loading' }
    | { status: 'error' }
    | { status: 'ready'; items: ConnectorManifest[] };

function CatalogRow({ testId, payload, label, icon, disabled, onSelect }: {
    testId: string;
    payload: string;
    label: string;
    icon: ReactNode;
    disabled: boolean;
    onSelect?: (type: StudioTaskType, keyboardActivated: boolean) => void;
}) {
    const content = (
        <>
            <span aria-hidden className="flex h-8 w-8 shrink-0 items-center justify-center overflow-hidden rounded-lg bg-muted text-muted-foreground">{icon}</span>
            <span className="min-w-0 flex-1 break-words font-medium">{label}</span>
            {!onSelect && <GripVertical className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden />}
        </>
    );
    const classes = cn(
        'group flex min-h-11 w-full items-center gap-2 rounded-md px-2 py-2 text-left text-sm text-foreground motion-safe:transition-colors',
        !disabled && 'hover:bg-accent hover:text-accent-foreground',
        disabled ? 'cursor-not-allowed opacity-60' : onSelect ? 'cursor-pointer' : 'cursor-grab active:cursor-grabbing',
    );
    const drag = (event: DragEvent<HTMLElement>) => {
        if (disabled) {
            event.preventDefault();
            return;
        }
        event.dataTransfer.setData(STUDIO_TASK_DRAG_MIME, payload);
        event.dataTransfer.effectAllowed = 'copy';
    };
    // Browse rows are draggable, not fake buttons: only wired-add mode has a click action.
    return (
        <li>
            {onSelect ? (
                <button type="button" data-testid={testId} draggable={!disabled} disabled={disabled}
                    onDragStart={drag} onClick={event => onSelect(payload as StudioTaskType, event.detail === 0)}
                    className={cn(classes, 'focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-inset')}>
                    {content}
                </button>
            ) : (
                <div data-testid={testId} draggable={!disabled} onDragStart={drag} className={classes}>
                    {content}
                </div>
            )}
        </li>
    );
}

function ConnectorIcon({ src, initials }: { src?: string; initials: string }) {
    const [failed, setFailed] = useState(false);
    return src && !failed
        ? <img src={src} alt="" className="h-5 w-5 object-contain" onError={() => setFailed(true)} />
        : <span className="text-xs font-semibold text-muted-foreground">{initials}</span>;
}

export function StudioTaskCatalog({
    open,
    onOpenChange,
    onBrowseOpen,
    onSelectType,
    disabled = false,
    allowedTypes,
}: StudioTaskCatalogProps) {
    const [searchQuery, setSearchQuery] = useState('');
    const [connectorState, setConnectorState] = useState<ConnectorState>({ status: 'loading' });
    const [attempt, setAttempt] = useState(0);
    const searchRef = useRef<HTMLInputElement>(null);
    const openButtonRef = useRef<HTMLButtonElement>(null);
    const closeButtonRef = useRef<HTMLButtonElement>(null);
    const previousFocus = useRef<HTMLElement | null>(null);
    const restoreFocus = useRef(false);
    const panelId = useId();
    const titleId = useId();
    const instructionId = useId();

    useEffect(() => {
        let cancelled = false;
        connectorApi.list()
            .then(data => {
                if (!cancelled) setConnectorState({ status: 'ready', items: data.filter(c => c.taskType === 'CONNECTOR_TASK') });
            })
            .catch(() => {
                if (!cancelled) setConnectorState({ status: 'error' });
            });
        return () => { cancelled = true; };
    }, [attempt]);

    useLayoutEffect(() => {
        if (open) {
            previousFocus.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
            if (!disabled) searchRef.current?.focus();
        } else if (restoreFocus.current) {
            restoreFocus.current = false;
            // Canvas Add controls stay mounted; the collapsed catalog opener is recreated.
            const previous = previousFocus.current;
            if (previous?.isConnected && previous !== document.body) previous.focus();
            else openButtonRef.current?.focus();
        }
    }, [open, disabled]);

    const close = () => {
        restoreFocus.current = true;
        onOpenChange(false);
    };
    const retry = () => {
        if (disabled) return;
        // The Retry button disappears while loading. Keep focus in the panel
        // on a stable control, without opening a touch device's text keyboard.
        closeButtonRef.current?.focus({ preventScroll: true });
        setConnectorState({ status: 'loading' });
        setAttempt(value => value + 1);
    };
    const needle = searchQuery.trim().toLowerCase();
    const catalogItems = TASK_PALETTE.filter(item =>
        item.type !== 'CONNECTOR_TASK'
        && (!allowedTypes || allowedTypes.includes(item.type))
        && item.label.toLowerCase().includes(needle),
    );
    const appsAllowed = !allowedTypes || allowedTypes.includes('CONNECTOR_TASK');
    const integrationItems = appsAllowed && connectorState.status === 'ready'
        ? connectorState.items.filter(item => item.displayName.toLowerCase().includes(needle))
        : [];
    const noMatches = catalogItems.length === 0 && integrationItems.length === 0
        && (!appsAllowed || connectorState.status === 'ready');

    return (
        <div className={cn(
            'relative flex min-h-0 shrink-0 flex-col border-l border-border bg-card motion-safe:transition-[width] motion-safe:duration-200',
            open ? 'w-12 md:w-64 lg:w-72' : 'w-12',
            disabled && 'opacity-60',
        )}>
            {open ? (
                <aside
                    id={panelId}
                    aria-labelledby={titleId}
                    aria-describedby={instructionId}
                    onKeyDown={event => {
                        if (event.key === 'Escape') {
                            event.stopPropagation();
                            event.preventDefault();
                            close();
                        }
                    }}
                    className="absolute inset-y-0 right-0 z-20 flex w-72 max-w-[calc(100vw-3rem)] min-h-0 flex-col border-l border-border bg-card text-card-foreground shadow-lg md:static md:w-full md:max-w-none md:border-l-0 md:shadow-none"
                >
                    <div className="flex items-center justify-between gap-2 border-b border-border px-3 py-2">
                        <h2 id={titleId} className="text-sm font-semibold tracking-tight">Task catalog</h2>
                        <Button ref={closeButtonRef} type="button" variant="ghost" size="icon" className="h-11 w-11 shrink-0"
                            onClick={close} aria-label="Close task catalog">
                            <X aria-hidden className="h-4 w-4" />
                        </Button>
                    </div>
                    <div className="space-y-2 border-b border-border p-3">
                        <p id={instructionId} className="text-xs leading-relaxed text-muted-foreground">
                            {onSelectType ? 'Choose a task to add at the selected connection.'
                                : 'Drag a task onto the canvas. To add without dragging, use an Add task control on the canvas.'}
                        </p>
                        <label htmlFor={panelId + '-search'} className="sr-only">Search tasks</label>
                        <div className="relative">
                            <Search aria-hidden className="pointer-events-none absolute left-2.5 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
                            <input id={panelId + '-search'} ref={searchRef} type="search" placeholder="Search tasks…"
                                value={searchQuery} disabled={disabled} onChange={event => setSearchQuery(event.target.value)}
                                className="min-h-11 w-full rounded-md border border-input bg-background py-2 pl-8 pr-2 text-sm text-foreground placeholder:text-muted-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                                data-testid="task-catalog-search" />
                        </div>
                    </div>
                    <div className="min-h-0 flex-1 space-y-3 overflow-y-auto p-2" data-testid="task-catalog-list">
                        {catalogItems.length > 0 && (
                            <section aria-label="Built-in tasks">
                                <h3 className="px-2 py-1.5 text-xs font-semibold text-muted-foreground">Built-in</h3>
                                <ul className="space-y-0.5">
                                    {catalogItems.map(item => {
                                        const Icon = item.icon;
                                        return <CatalogRow key={item.type} testId={`catalog-item-${item.type}`} payload={item.type}
                                            label={item.label} icon={<Icon className="h-4 w-4" />} disabled={disabled} onSelect={onSelectType} />;
                                    })}
                                </ul>
                            </section>
                        )}
                        {appsAllowed && (
                            <section aria-label="App tasks">
                                <h3 className="px-2 py-1.5 text-xs font-semibold text-muted-foreground">Apps</h3>
                                {connectorState.status === 'loading' && <p role="status" className="px-2 py-3 text-sm text-muted-foreground">Loading apps…</p>}
                                {connectorState.status === 'error' && <ErrorBanner title="Apps unavailable"
                                    message="App tasks could not be loaded." onRetry={disabled ? undefined : retry}
                                    className="[&_button]:min-h-11 [&_button]:min-w-11" />}
                                {integrationItems.length > 0 && (
                                    <ul className="space-y-0.5">
                                        {integrationItems.map(item => {
                                            const iconSrc = item.icon?.startsWith('http') ? item.icon : item.icon ? `/connectors/${item.icon}` : undefined;
                                            const initials = item.displayName.split(' ').slice(0, 2).map(word => word[0]).join('').toUpperCase();
                                            const payload = JSON.stringify({
                                                type: 'CONNECTOR_TASK', connectorId: item.connectorId,
                                                connectorName: item.displayName, connectorIcon: iconSrc ?? '',
                                            });
                                            return <CatalogRow key={item.connectorId} testId={`catalog-item-connector-${item.connectorId}`}
                                                payload={payload} label={item.displayName} disabled={disabled} onSelect={onSelectType}
                                                icon={<ConnectorIcon key={iconSrc ?? ''} src={iconSrc} initials={initials} />} />;
                                        })}
                                    </ul>
                                )}
                                {connectorState.status === 'ready' && integrationItems.length === 0 && !noMatches && (
                                    <p className="px-2 py-2 text-xs text-muted-foreground">No matching apps.</p>
                                )}
                            </section>
                        )}
                        {noMatches && <p role="status" className="rounded-md border border-dashed p-3 text-sm text-muted-foreground">
                            No matching task types for this connection.
                        </p>}
                    </div>
                </aside>
            ) : (
                <Hint content="Task catalog" side="left">
                    <button ref={openButtonRef} type="button" disabled={disabled} onClick={() => {
                        onBrowseOpen?.();
                        onOpenChange(true);
                    }}
                        className="flex h-full w-full min-w-11 min-h-[120px] flex-col items-center justify-center gap-2 px-1 py-4 text-muted-foreground hover:bg-accent hover:text-accent-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring disabled:cursor-not-allowed"
                        aria-label="Open task catalog" aria-expanded={false}>
                        <ChevronRight aria-hidden className="h-4 w-4 rotate-180" />
                        <span className="text-xs font-semibold [writing-mode:vertical-rl]">Tasks</span>
                    </button>
                </Hint>
            )}
        </div>
    );
}
