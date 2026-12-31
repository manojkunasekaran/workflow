import { StrictMode, useState } from 'react';
import { createRoot } from 'react-dom/client';
import '@/index.css';
import { QuotaUsageDashboard } from '@/features/settings/components/quota/QuotaUsageDashboard';
import type { QuotaDashboardState } from '@/features/settings/components/quota/quotaUsage';
import { quotaFixture, largeQuotaFixture } from '@/features/settings/components/quota/__tests__/quotaFixtures';

const scenarios = ['available', 'large', 'dst', 'loading', 'denied', 'empty', 'unavailable', 'malformed'] as const;
type Scenario = typeof scenarios[number];
function isScenario(raw: string): raw is Scenario {
    return (scenarios as readonly string[]).includes(raw);
}

function fixture(scenario: Scenario): QuotaDashboardState {
    switch (scenario) {
        case 'available': return { status: 'available', snapshot: quotaFixture() };
        case 'large': return { status: 'available', snapshot: largeQuotaFixture() };
        case 'malformed': return { status: 'available', snapshot: { ...quotaFixture(), zone: 'synthetic-invalid-zone' } };
        case 'dst': {
            const snapshot = quotaFixture();
            snapshot.zone = 'America/New_York';
            snapshot.evaluatedAtUtc = '2026-03-08T16:00:00Z';
            for (const pool of [snapshot.production, snapshot.test]) {
                pool.daily.windowStartUtc = '2026-03-08T05:00:00Z';
                pool.daily.nextResetUtc = '2026-03-09T04:00:00Z';
                pool.monthly.windowStartUtc = '2026-03-01T05:00:00Z';
                pool.monthly.nextResetUtc = '2026-04-01T04:00:00Z';
            }
            return { status: 'available', snapshot };
        }
        default: return { status: scenario };
    }
}

const params = new URLSearchParams(location.search);
document.documentElement.classList.toggle('dark', params.get('theme') === 'dark');
function QaHarness() {
    const requested = params.get('scenario') ?? '';
    const [scenario, setScenario] = useState<Scenario>(isScenario(requested) ? requested : 'available');
    const [reads, setReads] = useState(0);
    return (
        <div className="mx-auto max-w-6xl p-[var(--density-page-p)] space-y-5">
            <div className="rounded-lg border bg-muted p-3 flex flex-wrap items-center gap-3">
                <p className="text-sm font-semibold">QA only: local synthetic quota projection</p>
                <label className="text-sm" htmlFor="scenario">Fixture scenario</label>
                <select id="scenario" value={scenario} className="rounded-md border bg-background text-foreground p-2"
                    onChange={event => { if (isScenario(event.target.value)) setScenario(event.target.value); }}>
                    {scenarios.map(value => <option key={value} value={value}>{value}</option>)}
                </select>
                <p className="text-xs text-muted-foreground">Fixture refresh count: {reads}</p>
            </div>
            <QuotaUsageDashboard state={fixture(scenario)} onRefresh={() => setReads(previous => previous + 1)} />
        </div>
    );
}

createRoot(document.getElementById('quota-qa-root')!).render(<StrictMode><QaHarness /></StrictMode>);
