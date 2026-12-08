# Homedir Architecture Documentation

## Overview
This document describes architectural patterns, design decisions, and technical guidelines for the Homedir codebase.

## Key Improvements (Issue #733)

### 1. H2 Database Path Externalization ✅
- **File**: CommunityVoteService.java
- **Change**: The H2 database **path** is configurable via `community.votes.db.path` (no longer a hardcoded location); credentials are **not** externalized
- **Configuration**: Use `community.votes.db.path` (defaults to `data/community/votes/community-votes`)
- **Note**: The connection still uses hardcoded embedded-H2 credentials (`DriverManager.getConnection(jdbcUrl, "sa", "")` in `CommunityVoteService.connection()`), which is acceptable for an embedded file database but should be externalized if credentials ever need to change

### 2. HTTP Client Reuse ✅
- **Pattern**: Singleton HttpClient instances (not per-request)
- **GithubService**: Already correct
- **DiscordLinkService**: Needs refactoring (documented)

### 3. Documentation ✅  
- Architecture patterns documented
- Implementation guide created

## Design Patterns

### Persistence
- File-based JSON with atomic writes (PersistenceService)
- H2 embedded for votes (path configurable via `community.votes.db.path`; embedded credentials `sa`/`""` hardcoded)
- Schema versioning

### Concurrency
- Synchronized blocks (EconomyService.stateLock)
- AtomicReference for caches
- Concurrent collections

### HTTP Clients
- Singleton pattern (application-scoped)
- Configure timeouts upfront
- Reuse across requests

## Pending Improvements
- AppMessages.java split by domain (7358 lines → multiple files, still pending)
- WebSocket race condition fixes
- Bounded deduplication maps
- Template i18n improvements

See the project backlog and archive for refactoring implementation details.
