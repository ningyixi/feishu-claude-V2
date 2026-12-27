# Backend Development Guidelines

> Best practices for backend development in this project.

---

## Overview

This directory contains guidelines for backend development. Fill in each file with your project's specific conventions.

---

## Guidelines Index

| Guide | Description | Status |
|-------|-------------|--------|
| [Directory Structure](./directory-structure.md) | Module organization and file layout | To fill |
| [Database Guidelines](./database-guidelines.md) | ORM patterns, queries, migrations, derived-mutation tx contract | Partial |
| [Error Handling](./error-handling.md) | Error types, crawl failure grading, soft-404 content guards | Partial |
| [Quality Guidelines](./quality-guidelines.md) | Forbidden/required patterns, build-from-git rule, tx-aware testing | Partial |
| [Router A2A](./router-a2a.md) | Local agent dispatch and protocol checks | Implemented |
| [Terminal Session](./terminal-session.md) | Persistent CLI turns, watchdog idle/hard timeout and restart contracts | Implemented |
| [Supplier Context](./supplier-context.md) | Supplier context and workflow contracts | Implemented |
| [Supplier Wiki](./supplier-wiki.md) | TEXT/WIKI modes, compilation, delivery and experiment receipts | Implemented |
| [Supplier Workflow](./supplier-workflow.md) | Flowable processes, human tasks, files, notifications and recovery | Implemented |
| [Supplier Eval](./supplier-eval.md) | 代码质量测评：执行结果判定、分母诚实、只读安全闸、扫描根拆分、执行记录契约 | Implemented |
| [Logging Guidelines](./logging-guidelines.md) | Structured logging, log levels | To fill |

---

## How to Fill These Guidelines

For each guideline file:

1. Document your project's **actual conventions** (not ideals)
2. Include **code examples** from your codebase
3. List **forbidden patterns** and why
4. Add **common mistakes** your team has made

The goal is to help AI assistants and new team members understand how YOUR project works.

---

**Language**: All documentation should be written in **English**.
