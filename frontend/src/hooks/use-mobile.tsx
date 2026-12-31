import * as React from "react"

const MOBILE_BREAKPOINT = 768

export function useIsMobile(onWideViewport?: () => void) {
  const [isMobile, setIsMobile] = React.useState<boolean | undefined>(undefined)

  React.useEffect(() => {
    // Match Tailwind md exactly, including fractional CSS viewport widths.
    const mql = window.matchMedia(`(min-width: ${MOBILE_BREAKPOINT}px)`)
    const onChange = () => {
      const mobile = !mql.matches
      setIsMobile(mobile)
      if (!mobile) onWideViewport?.()
    }
    mql.addEventListener("change", onChange)
    onChange()
    return () => mql.removeEventListener("change", onChange)
  }, [onWideViewport])

  return !!isMobile
}
