# Responsive app shell

The app shell fits the dynamic viewport (including changing mobile browser
chrome); the routed feature owns its scroll region. Below the existing 768px
sidebar breakpoint, a persistent, labeled app-bar button opens the Radix
navigation sheet. Escape, explicit close, or route changes dismiss it; the
dialog returns focus to its trigger. Desktop collapse preferences remain
independent of the mobile drawer. The shared PageHeader allows its title and
action groups to wrap instead of clipping at narrow widths. Preserve that
behavior in new features, keep controls keyboard-operable, and test common
phone/tablet sizes. Dense tables and the workflow canvas may require their
own viewport strategy; they must not force horizontal overflow on the app shell.
