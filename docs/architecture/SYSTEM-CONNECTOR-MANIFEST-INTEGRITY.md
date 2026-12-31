# System connector manifest integrity

CI exposed skipped system manifests during startup: Dropbox Search Files
`path`, and OneDrive Create Share Link `type` and `scope`, were JSON booleans
rather than enum strings. All three are string-valued inputs (folder path,
link type default `view`, link scope default `anonymous`), so the repair only
sets their field schema type to `STRING`; scripts, defaults, required flags
and connector endpoints are unchanged.

The common-module JUnit dynamic inventory test discovers every shipped
`connectors/*.json` and `connectors/triggers/*.json` resource, parses each
with the corresponding existing Jackson model and identifies failures by file
and Jackson property path. It rejects ordinal enum coercion and trailing JSON
while retaining Boot-compatible additive-property handling. Both inventories
must be nonempty. No connector is called; no credentials, database or network
are involved. This is a CI data-contract check, not a runtime provider health
or security certification. Existing seeder failure behavior is unchanged.

Run from backend: `mvn -pl modules/common -am test`.
