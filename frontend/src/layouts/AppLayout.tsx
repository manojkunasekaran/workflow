import { SidebarProvider } from '@/components/ui/sidebar';
import { AppSidebar } from '@/layouts/AppSidebar';
import { Button } from '@/components/ui/button';
import { SheetTrigger } from '@/components/ui/sheet';
import { Menu, Workflow } from 'lucide-react';
import { Outlet } from 'react-router-dom';

export default function AppLayout() {
    return (
        <SidebarProvider className="h-dvh min-h-0 overflow-hidden">
            <AppSidebar />
            <main data-testid="app-layout-main" className="flex h-full min-w-0 flex-1 flex-col overflow-hidden motion-safe:transition-all motion-safe:duration-300 motion-safe:ease-in-out">
                <div className="flex shrink-0 items-center gap-2 border-b border-border bg-background px-3 py-1 md:hidden">
                    <SheetTrigger asChild>
                        <Button
                            data-testid="mobile-navigation-trigger"
                            type="button"
                            variant="ghost"
                            size="icon"
                            className="h-11 w-11 shrink-0"
                            aria-label="Open navigation"
                        >
                            <Menu aria-hidden="true" />
                        </Button>
                    </SheetTrigger>
                    <Workflow aria-hidden="true" className="h-4 w-4 text-primary" />
                    <span className="text-sm font-semibold">Workflow</span>
                </div>
                <div className="flex min-h-0 w-full flex-1 flex-col overflow-hidden">
                    <Outlet />
                </div>
            </main>
        </SidebarProvider>
    );
}
