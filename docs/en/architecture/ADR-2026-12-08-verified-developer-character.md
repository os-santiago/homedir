# ADR-2026-12-08: Verified developer character

- **Status:** Proposed
- **Date:** 2026-12-08
- **Deciders:** Homedir maintainers
- **Supersedes:** none. It changes the purpose of the existing gamification and reputation modules.

## Context

Homedir is being consolidated into a developer platform. Each user's profile is a **living professional and competency profile**, presented as a game character. Unlike self-declared profiles, where anyone can write anything, every attribute of the character must come from a **verifiable source of truth**.

Starting point (December 2026):

- **Linking proves only identity.** GitHub linking (`private_/GithubLinkService`, scope `read:user user:email`) stores `login`, `id`, `avatarUrl` and `profileUrl`. It ingests no evidence of work.
- **XP and reputation are self-generated.** They come from activity inside the platform (`GamificationActivity`: daily check-in, viewing content, voting, quests), so they are not evidence of real work.
- **Some pieces can be reused:** `QuestClass` (Engineer, Scientist, Warrior, Mage), level progression (`QuestService.xpForLevel`), achievements, the reputation hub, bounty hunters (built on GitHub issues and PRs), economy and notifications.
- **No production environment exists.** The platform must run the same way locally and in certification environments, without hard dependencies on outbound internet, production secrets or a specific host.

## Decision

Introduce a **Verified Evidence Ledger** and a deterministic **Character Sheet**, and separate them from engagement scoring.

### Principles

1. **Only verifiable evidence moves character stats.** Self-declared data, such as a bio or claimed skills, may be shown, but it is labelled "self-declared" and never affects stats, level, class or competencies.
2. **Evidence is fetched by the server from the source.** Users never upload evidence. Linking an account with OAuth proves control of the identity. The source API, or an issuer-signed credential, proves the facts.
3. **Every point has provenance.** Each attribute value can be explained: "why do I have this?" lists the evidence items that produced it, each with its source, external id, URL and the time it was observed.
4. **Derivation is deterministic and versioned.** `character = derive(evidence, ruleset@version)`. It is a pure function that can be recomputed at any time. Ruleset changes are versioned, documented and publicly readable.
5. **Anti-gaming is built in.** Weight signals that are hard to fake: PRs merged into repositories with other maintainers, reviews given to others, issues resolved by others, and releases. Down-weight or exclude self-owned repository noise (self-merges, forks, bulk commits), cap per time window, and deduplicate by `(source, externalId)`.
6. **Privacy and consent.** Public data only, by default. A source contributes only after the user opts in, and unlinking a source removes its evidence. Data minimization: store only the facts the ruleset needs, never source code.
7. **Engagement stays separate.** Existing participation XP (check-ins, votes, quests on the platform) moves to a **Community** track. It is visible but never mixed into verified stats. The economy stays and may later reward verified milestones.
8. **Environment-agnostic.** Source adapters work against recorded fixtures in tests and certification environments. Live sync is optional and runs in the background with bounded timeouts. It never blocks startup or requests (see #1577 and #1592).

### Domain model

- **EvidenceItem** (deduplicated by `source + externalId`; immutable core facts, re-observable metrics and eligibility, see ruleset §1.3): `userId`, `source` (`github`, later `gitlab`, `openbadges`, ...), `kind`, `externalId`, `url`, `subject` (for example the repository), `occurredAt`, `observedAt`, `attributes` (languages, topics, size signals), `verification` (`method`: `oauth-linked-api` or `issuer-signed-credential`; `issuer`; `verifiedAt`), and `contentHash`.
- **Evidence kinds, GitHub v1:** `pr_merged` (authored, merged by someone else, in a repository the user does not own, or one with other maintainers), `review_submitted` (on others' PRs), `issue_resolved` (authored issues closed as completed in repositories the user does not own), `release_published` (in maintained repositories), `repo_maintained` (non-fork repositories with external contributors or stars from distinct users).
- **Evidence kinds, later:** `certification` (Open Badges 3.0 / W3C Verifiable Credentials, verified by issuer signature, or issuer APIs such as Credly), `package_published` (npm, Maven Central), and other forges.
- **Ruleset** (versioned): maps evidence to:
  - **Attributes** (character stats): *Craft* (merged contributions), *Collaboration* (reviews and cross-repository work), *Stewardship* (maintaining, triage, releases), *Breadth* (distinct languages and ecosystems), *Consistency* (active weeks), *Impact* (adoption of the work), *Knowledge* (verified certifications).
  - **Competencies:** a tree derived from the languages and topics of the evidence and from certification domains (for example Java, Kubernetes, Security).
  - **Class:** derived from the dominant competency distribution and mapped to the existing `QuestClass`.
  - **Level:** derived from verified XP with the existing progression curve.
- **CharacterSheet:** a read model holding attributes, competencies, class, level, achievements derived from evidence, the ruleset version, and the provenance index.

### Module structure

A new module, `com.scanales.homedir.character`, follows the module template from #1597:

- `EvidenceSource` SPI, one adapter per platform: `GithubEvidenceSource` first, then `OpenBadgesEvidenceSource`.
- `EvidenceLedger`, persisted through `SnapshotStore`: append-only, idempotent and per user.
- `CharacterRuleset`, a versioned, pure and fully unit-tested derivation.
- `CharacterSheetService`, which derives and caches the sheet and explains provenance.
- `EvidenceSyncService`, a background, bounded, rate-limit-aware sync that honours `homedir.outbound.enabled`.
- Public character page: `/u/{handle}`, in EN and ES.
- Behind the feature flag `character.enabled`, default off until the MVP is validated.

## Consequences

**Positive:**
- The profile reflects verifiable work, with an explainable origin for every value.
- Sources are pluggable, so certifications and other forges add adapters without touching the core.
- The derivation is testable offline with fixtures.

**Negative and risks:**
- GitHub API rate limits; mitigated with incremental sync, cursors and caching.
- Ruleset fairness disputes; mitigated with a public ruleset, versioning and provenance.
- Private contributions are invisible; this is accepted, because verifiability requires public evidence or an issuer signature.

**Migration:**
- Existing XP stays on the Community track. Verified stats start empty and fill after a user links and opts in to a source.

## Delivery increments

1. This ADR and the ruleset v1 specification.
2. Evidence ledger, `EvidenceSource` SPI and a fixture-backed GitHub adapter, all offline-tested.
3. Live GitHub sync: bounded, incremental, opt-in.
4. Character sheet derivation plus provenance ("explain this stat").
5. Public character page and private sheet view (EN/ES).
6. Verified certifications source (Open Badges 3.0 / Verifiable Credentials).
7. Anti-gaming hardening, ruleset governance and a public changelog.
