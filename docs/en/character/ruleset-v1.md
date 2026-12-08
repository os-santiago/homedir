# Verified character ruleset v1

- **Ruleset id:** `v1`
- **Status:** Proposed
- **Design:** [ADR-2026-12-08: Verified developer character](../architecture/ADR-2026-12-08-verified-developer-character.md)

This ruleset is public. Implementation must follow it exactly, and every rule has an identifier (`CRAFT-PR`, ...) that appears in the provenance of each point. Any change creates a new ruleset version with a changelog entry. Every character sheet records the version it was derived with.

## 1. Inputs

The only input is the user's evidence ledger: items from linked, opted-in sources, fetched by the server. Self-declared profile data is never an input.

### 1.1 Evidence kinds (GitHub, v1)

| Kind | Eligible when | Not eligible |
|---|---|---|
| `pr_merged` | Authored by the user, merged, and **either** merged by someone else **or** in a repository the user does not own | Self-merged in the user's own repo; repos that are forks owned by the user; bot authors; zero-line changes |
| `review_submitted` | Review by the user on a PR **authored by someone else**, state `APPROVED` or `CHANGES_REQUESTED`, or `COMMENTED` with at least 20 characters of review text | Reviews on the user's own PRs; empty comments |
| `issue_resolved` | Issue authored by the user, closed with reason `completed`, in a repository the user does not own | Issues closed as `not_planned` or duplicate; issues in the user's own repos |
| `release_published` | Release published by the user in a repo that has at least 1 external contributor (a merged PR from another account) or at least 5 distinct stargazers | Draft and pre-release tags; more than 1 per repo per 7 days |
| `repo_maintained` | Non-fork repo owned by the user with at least 1 external contributor | Forks; repos with no external contributors |

An **external contributor** is a distinct account, not the user and not a bot, that has a merged PR in the repository.

### 1.1.1 Ineligibility reason codes

Ineligible items are recorded with exactly one reason code, which is shown in provenance as `ineligible:<code>`:

| Code | Applies to | Meaning |
|---|---|---|
| `self-merged-own-repo` | `pr_merged` | Merged by the author in a repo the author owns |
| `fork-owned-by-user` | `pr_merged`, `repo_maintained` | The repository is a fork owned by the user |
| `bot-author` | `pr_merged` | Authored by a bot account |
| `zero-line-change` | `pr_merged` | 0 additions and 0 deletions (a missing count is not zero) |
| `own-pr-review` | `review_submitted` | Review on the user's own PR |
| `empty-review` | `review_submitted` | `COMMENTED` with fewer than 20 characters of review text |
| `dismissed-review` | `review_submitted` | The review was dismissed |
| `not-planned` | `issue_resolved` | Closed as not planned |
| `duplicate` | `issue_resolved` | Closed as duplicate |
| `not-completed` | `issue_resolved` | Closed without a `completed` reason (a missing reason counts as not completed) |
| `own-repo-issue` | `issue_resolved` | Issue in a repo the user owns |
| `prerelease` | `release_published` | The release is a pre-release |
| `repo-below-release-threshold` | `release_published` | The repo has no external contributor and fewer than 5 stargazers |
| `release-rate-limited` | `release_published` | Another release in the same repo counted in the previous 7 days |
| `no-external-contributors` | `repo_maintained` | No external contributor |
| `reversed-at-source` | any | A previously eligible item reversed at the source (see 1.3) |

### 1.1.2 Non-final states are not recorded

Items whose source state is not final are **skipped, not recorded**: unmerged PRs, open issues, pending reviews and draft releases. Recording them would freeze them under deduplication, so they are recorded once they reach a final state.

Each item records `language` (the repository's primary language), `topics` (repository topics), `size` (additions plus deletions, for `pr_merged`), `stargazers` (distinct count, for `repo_maintained`) and `occurredAt`.

**Deduplication:** an item is unique by `(source, externalId)`. Importing the same item again never changes the sheet. At most one `review_submitted` counts per PR per user (the first eligible review wins; ineligible reviews are still recorded).

### 1.3 Facts that change over time

The **identity and core facts** of an item (`source`, `externalId`, `kind`, author, repository, `occurredAt`, `size`) are immutable once recorded. Some facts legitimately change, and a later observation of the same item is handled like this:

- **Metrics** (`stargazers`, the external contributor count on `repo_maintained`) are updated by re-observation. The item keeps its identity, the metric and `observedAt` are replaced, and the sheet is re-derived. Metrics always reflect the latest observation.
- **Eligibility can be re-evaluated on re-observation.** An ineligible item may become eligible (a pre-release promoted to a release; a repo that gains its first external contributor). An eligible item becomes ineligible only when the source shows a reversal (an issue reopened, or a release deleted), recorded as `reversed-at-source`.
- Re-observation never creates a second item. Provenance shows the latest observation and when it happened.

### 1.4 Sync obligations

Adapters evaluate rate-based rules on the data they receive. A sync must therefore pass, for each repository, at least the previous 7 days of releases (for `release-rate-limited`), and must re-observe `repo_maintained` items at least once per sync cycle.

### 1.2 Evidence kinds (later sources)

`certification` (v1 placeholder, enabled with the certifications source): a credential whose issuer signature and recipient binding are verified (Open Badges 3.0 / W3C VC) or that the issuer's API confirms. Expired or revoked credentials are not eligible.

## 2. Raw points per evidence item

| Rule | Evidence | Attribute | Points |
|---|---|---|---|
| `CRAFT-PR` | `pr_merged` | Craft | size < 10 → 1, size < 200 → 2, size ≥ 200 → 3 (capped: big diffs do not scale) |
| `COLLAB-REVIEW` | `review_submitted` | Collaboration | 1 |
| `COLLAB-CROSS` | `pr_merged` in a repo the user does not own | Collaboration | +1 |
| `STEW-RELEASE` | `release_published` | Stewardship | 2 |
| `STEW-REPO` | `repo_maintained` | Stewardship | 3 (once per repo) |
| `STEW-ISSUE` | `issue_resolved` | Stewardship | 1 |
| `IMPACT-STARS` | `repo_maintained` | Impact | `min(10, floor(log2(1 + stargazers)))` per repo |
| `KNOW-CERT` | `certification` | Knowledge | 5 per active certification |

Two attributes are computed from the whole set rather than per item:

| Rule | Attribute | Points |
|---|---|---|
| `BREADTH-LANG` | Breadth | 5 × the number of distinct languages with at least 3 eligible `pr_merged` or `repo_maintained` items |
| `CONSIST-WEEKS` | Consistency | the number of distinct ISO weeks in the last 52 with at least 1 eligible item |

## 3. Anti-gaming

- `CAP-WINDOW`: at most **20 raw points per attribute per user per rolling 7-day window**. Points beyond the cap are recorded in provenance as `capped` and do not count.
- Ineligible items (section 1.1) contribute 0 and are listed in provenance as `ineligible` with the reason, so users can see why something did not count.
- Size buckets cap the reward for bulk or generated changes.

## 4. Attribute values

For each attribute: `value = min(100, round(10 × sqrt(points)))`, where `points` is the sum after caps. The square root gives diminishing returns, so steady real work beats bursts.

## 5. Verified XP and level

- `verifiedXp = 10 × (sum of counted raw points across all attributes)`.
- The level comes from the existing progression curve (`QuestService.xpForLevel`): the highest level whose threshold is ≤ `verifiedXp`.
- Community-track XP (participation on the platform) never adds to `verifiedXp`.

## 6. Competencies

- One competency per language and per mapped topic, scored by the number of eligible items tagged with it.
- Tiers: **Novice** ≥ 1, **Practitioner** ≥ 10, **Expert** ≥ 40, **Master** ≥ 120 items.
- Topic-to-domain map (v1): `kubernetes, docker, devops, terraform, cloud, sre` → Platform; `machine-learning, ai, data, llm, analytics` → Data/AI; `security, appsec, cryptography` → Security; `frontend, ui, ux, react, vue, css, accessibility` → UX; `automation, ci, github-actions, testing` → Automation.

## 7. Class

The class is the domain group with the largest share of eligible items:

| Class | Domains and typical languages |
|---|---|
| Engineer 🛡️ | Platform: Go, Shell, HCL, Dockerfile, plus Platform topics |
| Scientist 🔬 | Data/AI: Python with Data/AI topics, Jupyter Notebook, R, Julia |
| Warrior ⚔️ | App dev and Security: Java, Kotlin, C#, Rust, C++, plus Security topics |
| Mage 🪄 | Automation and UX: JavaScript, TypeScript, CSS, HTML, plus UX or Automation topics |

- Fewer than 5 eligible items → **Unclassed**.
- Ties go to the domain with the most recent eligible item.
- A language with no topic match maps by the table. An unknown language contributes to competencies but not to class.

## 8. Provenance

Every counted, capped or ineligible item is recorded per attribute as `(evidenceId, ruleId, points, status)`, where status is `counted`, `capped` or `ineligible:<reason>`. "Explain" views render this list with the item's source URL.

## 9. Worked examples

1. **One external PR.** A PR of 120 lines in `octo/lib`, owned by someone else and merged by its maintainer → `CRAFT-PR` 2 (Craft) + `COLLAB-CROSS` 1 (Collaboration). Craft = round(10 × √2) = 14, Collaboration = 10. verifiedXp = 30.
2. **Self-merged in the user's own repo.** `pr_merged` is ineligible (self-merged, own repo) → 0 points, provenance `ineligible:self-merged-own-repo`.
3. **Burst.** 30 eligible reviews in one week → 30 raw Collaboration points, 20 counted and 10 recorded as `capped`.
4. **Maintainer.** A repo with 3 external contributors and 63 stargazers → `STEW-REPO` 3 + `IMPACT-STARS` floor(log2(64)) = 6.

## 10. Required test cases

The implementation must include tests for: each eligibility rule (eligible and ineligible), dedup on re-import, one review per PR, each size bucket, the 7-day cap boundary, each attribute formula, the level threshold mapping, competency tiers, class selection (including Unclassed and ties), determinism (same input gives the same sheet), and provenance completeness (every point is traceable).
