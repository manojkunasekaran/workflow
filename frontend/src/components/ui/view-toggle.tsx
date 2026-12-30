import { LayoutList, LayoutGrid } from "lucide-react"
import { Button } from "@/components/ui/button"
import { cn } from "@/lib/utils"

interface ViewToggleProps {
  value: 'list' | 'grid';
  onChange: (value: 'list' | 'grid') => void;
  listTestId?: string;
  gridTestId?: string;
}

export function ViewToggle({
  value,
  onChange,
  listTestId = 'view-toggle-list',
  gridTestId = 'view-toggle-grid',
}: ViewToggleProps) {
  return (
    <div className="inline-flex items-center rounded-lg bg-muted p-1">
      <Button
        type="button"
        variant="ghost"
        size="sm"
        data-testid={listTestId}
        onClick={() => onChange('list')}
        aria-label="List view"
        aria-pressed={value === 'list'}
        className={cn("h-8 w-8 px-0", value === 'list' && "bg-background shadow-sm")}
      >
        <LayoutList className="h-4 w-4" />
      </Button>
      <Button
        type="button"
        variant="ghost"
        size="sm"
        data-testid={gridTestId}
        onClick={() => onChange('grid')}
        aria-label="Grid view"
        aria-pressed={value === 'grid'}
        className={cn("h-8 w-8 px-0", value === 'grid' && "bg-background shadow-sm")}
      >
        <LayoutGrid className="h-4 w-4" />
      </Button>
    </div>
  )
}
