# DIET SYS V1

The Web UI keeps POS shell navigation, the shared checklist grid and write queue, measurement inputs, gallery library, NOTE links, identity editor, and metabolic statistics. DIET LOG runs the same LOG timeline, composer, post and attachment code as BLOG through /api/diet/log.

## Data and API

- Flyway V136 adds revisioned planner goal overlays. Challenge, milestone and shared-goal records keep their IDs and tables. The live projection uses c:, m: and g: source IDs. New goals use n: UUIDs. Editing or hiding an inherited goal only changes its planner overlay. Old clients may still write the legacy source. An existing overlay takes precedence when both are present.
- V137 adds a revisioned profile and the 15 vision slots. Both use private journal media. Existing gallery references remain available. Removing a slot removes its reference. Gallery deletion leaves a photo available through remaining profile, slot or camera references.
- V138 adds revisioned strategy lines. Existing measurement rows and goal/reference settings still feed the chart. Each view keeps its own selected date range.
- V139 isolates LOG tables in diet_log. BLOG tables and storage keys are unchanged. Files use the existing LOG object-storage identity and random keys. Historical Daily Note text and NOTE attachments continue to use their original records. The selected day panel reads the same checklist and measurement source as the dedicated screens.
- V140 adds one linked Threads account per owner, one-use OAuth state and a durable per-post publish state. It stores encrypted tokens and keeps publishing history independent of private post edits and removal.

## Threads configuration

Set DIET_THREADS_ENABLED only after validating the Meta Threads app ID, app secret, the exact HTTPS /diet/log redirect URI and a protected 32-byte token encryption key. The setting defaults to false. The Android clients continue to use the authenticated POS endpoints. A signed URL is issued only for a confirmed, attached PNG/JPEG photo up to 8 MB. External publication uses a separate, explicitly confirmed copy. A response lost after publish enters reconciliation and cannot automatically cause another publish request.

## ORBIT MCP

The existing five DIET/checklist read tools retain their contracts. get_diet_strategy_context adds goals that overlap the requested KST period and upcoming window, user strategy lines in kg and short, dated DIET LOG or Daily Note excerpts. Results use the current authorized owner, omit attachments and apply the existing ORBIT limits and content scrubbing.

## Deployment and recovery

Use a verified DEV database backup, then deploy API with Flyway before clients consume the new routes. Promote the reviewed scope to PROD only after DEV acceptance and Android release gates. No migration deletes or rewrites inherited data. For a Web issue, roll back Web first and keep the forward-compatible API and schema. Roll back MCP independently. Once the new API has stored profile or gallery photographs, keep the API revision with the V137 cleanup guard or release a compatibility fix. Never drop the added tables or restore an older snapshot over newer records as part of a routine rollback.
