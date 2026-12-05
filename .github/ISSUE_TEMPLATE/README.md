# Issue Templates - Guidelines

## Overview

These templates help contributors write issues that any contributor, human or agent, can understand, implement and validate without back-and-forth.

## 🎯 Key Principle: Atomic Issues

Work moves fastest with **atomic issues**: well-defined, single-purpose work units with clear acceptance criteria.

### Required Fields

All templates now include these **mandatory** fields:

1. **Problem Statement** - Clear description of what needs to be done
2. **Acceptance Criteria** - Maximum 2 testable, measurable criteria
3. **Affected Files** - Best guess at which files need changes
4. **Validation Command** - Executable command to verify the fix
5. **Complexity Estimation** - Simple / Medium / Complex

## 📝 Template Selection Guide

| Template | Use When |
|----------|----------|
| **Bug Report** | Something is broken and needs fixing |
| **Feature Request** | New functionality or enhancement needed |
| **Task** | Well-defined unit of work (implementation, refactoring, etc.) |

## ✅ Writing Good Issues

### Good Example (Simple - High Autonomy)

```markdown
## Problem Statement
Login page doesn't show validation errors when credentials are incorrect

## Acceptance Criteria
- [ ] Error message displays when login fails
- [ ] Error message is accessible (ARIA label present)

## Affected Files
- src/main/resources/templates/login.html
- src/main/java/com/scanales/homedir/web/LoginController.java

## Validation Command
mvn test -Dtest=LoginControllerTest::testInvalidCredentials

## Complexity
Simple

## Notes (Optional)
Additional context or dependencies.
```

**Why this works:**
- Single, specific problem
- 2 testable criteria
- Clear file scope
- Executable validation
- Realistic complexity estimate

### Bad Example (Low Autonomy)

```markdown
## Problem Statement
Improve the login system

## Acceptance Criteria
- [ ] Better UX
- [ ] More secure
- [ ] Faster
- [ ] Mobile-friendly

## Validation
Manual testing
```

**Why this fails:**
- Vague problem statement
- >2 criteria (requires decomposition)
- Subjective criteria ("better", "faster")
- No specific files
- No executable validation
- Unknown complexity

## 🔄 Decomposition Pattern

For complex work, use the **parent-child pattern**:

### Parent Issue
```markdown
Title: [Epic] Redesign Authentication System
Labels: epic, parent-issue

## Goal
Modern, secure authentication with SSO support

## Child Issues
- #1001 Add OAuth2 provider configuration
- #1002 Implement login UI with new design
- #1003 Add password reset flow
- #1004 Migrate existing user sessions
```

### Child Issue Example
```markdown
Title: Add OAuth2 provider configuration
Labels: child-issue
Parent: #1000

## Problem Statement
System needs OAuth2 configuration for Google SSO

## Acceptance Criteria
- [ ] OAuth2 config added to application.properties
- [ ] Google client ID/secret loaded from env vars

## Affected Files
- src/main/resources/application.properties
- src/main/java/com/scanales/homedir/config/SecurityConfig.java

## Validation Command
mvn test -Dtest=OAuth2ConfigTest

## Complexity
Simple

## Notes (Optional)
Additional context or dependencies.
```

## 📊 Complexity Guidelines

### Simple
- **Scope**: 1 file, <50 lines
- **Examples**: Fix typo, add validation, small config change

### Medium
- **Scope**: 2-3 files, <200 lines
- **Examples**: Add endpoint, refactor service, update UI component

### Complex (Consider Decomposition)
- **Scope**: >3 files or architectural decision
- **Examples**: New feature with DB schema, multi-layer changes
- **Recommendation**: Break into Simple/Medium child issues

## 🎓 Best Practices

### DO ✅
- Write one sentence problem statements
- Keep criteria testable and measurable
- Provide specific file paths
- Include executable validation commands
- Estimate complexity realistically
- Use labels consistently
- Link related issues

### DON'T ❌
- Mix multiple unrelated changes
- Use vague acceptance criteria
- Skip validation commands
- Ignore complexity estimates
- Create mega-issues without decomposition
- Duplicate existing issues

## 🔗 Related Documentation

- [Parent/Child/Epic Standard](../../config/docs/governance/PARENT_CHILD_EPIC_STANDARD.md) - Issue decomposition rules
- [Label Taxonomy](../../config/docs/governance/LABEL_TAXONOMY.md) - Labels and when to use them
