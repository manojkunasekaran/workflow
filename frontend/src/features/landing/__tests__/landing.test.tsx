import { describe, it, expect, vi } from 'vitest';
import { render, screen, fireEvent } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import LandingPage from '../LandingPage';

function CurrentLocation() {
    return <output data-testid="current-location">{useLocation().pathname}</output>;
}

describe('LandingPage Unit Tests', () => {
    it('A-013: Render all navigation cards', () => {
        render(<MemoryRouter><LandingPage /></MemoryRouter>);
        for (const name of ['workflows', 'executions', 'audits', 'settings']) {
            expect(screen.getByTestId(`landing-card-${name}`)).toBeInTheDocument();
        }
    });

    it('A-014: Each actual navigation link changes the router location', () => {
        render(
            <MemoryRouter>
                <LandingPage />
                <CurrentLocation />
            </MemoryRouter>
        );
        for (const name of ['workflows', 'executions', 'audits', 'settings']) {
            const link = screen.getByTestId(`landing-card-${name}`);
            expect(link).toHaveAttribute('href', `/${name}`);
            fireEvent.click(link);
            expect(screen.getByTestId('current-location')).toHaveTextContent(`/${name}`);
        }
    });

    it('A-015: Render without router context fails rather than providing broken navigation', () => {
        const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {});
        try {
            expect(() => render(<LandingPage />)).toThrow();
        } finally {
            consoleError.mockRestore();
        }
    });
});
