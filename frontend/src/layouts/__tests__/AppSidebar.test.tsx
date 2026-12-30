// Should read the rules before creating/updating the test files
import { describe, it, expect, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { SidebarProvider } from '@/components/ui/sidebar';
import { AppSidebar } from '../AppSidebar';

vi.mock('@/hooks/use-mobile', () => ({
    useMobile: vi.fn(),
    useIsMobile: vi.fn(() => false),
}));

describe('AppSidebar Audits Navigation', () => {
    it('[Happy] renders nav-link-audits pointing to /audits right after Executions', () => {
        render(
            <MemoryRouter initialEntries={['/audits']}>
                <SidebarProvider>
                    <AppSidebar />
                </SidebarProvider>
            </MemoryRouter>,
        );

        const auditsLink = screen.getByTestId('nav-link-audits');
        expect(auditsLink).toBeInTheDocument();
        expect(auditsLink).toHaveAttribute('href', '/audits');
        expect(auditsLink).toHaveTextContent('Audits');
        expect(auditsLink).toHaveAttribute('data-active', 'true');
    });

    it('[Negative] does not mark Audits link active when visiting /workflows', () => {
        render(
            <MemoryRouter initialEntries={['/workflows']}>
                <SidebarProvider>
                    <AppSidebar />
                </SidebarProvider>
            </MemoryRouter>,
        );

        const auditsLink = screen.getByTestId('nav-link-audits');
        expect(auditsLink).toHaveAttribute('data-active', 'false');
    });

    it('[Edge] preserves Audits link after Executions in sidebar order', () => {
        render(
            <MemoryRouter>
                <SidebarProvider>
                    <AppSidebar />
                </SidebarProvider>
            </MemoryRouter>,
        );

        const links = screen.getAllByRole('link');
        const hrefs = links.map((link) => link.getAttribute('href'));
        const execIndex = hrefs.indexOf('/executions');
        const auditsIndex = hrefs.indexOf('/audits');
        expect(execIndex).toBeGreaterThan(-1);
        expect(auditsIndex).toBe(execIndex + 1);
    });
});
