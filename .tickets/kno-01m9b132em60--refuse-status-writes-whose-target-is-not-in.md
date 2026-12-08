---
id: kno-01m9b132em60
title: Refuse status writes whose target is not in :statuses
status: open
type: feature
priority: 3
mode: hitl
created: '2026-12-08T14:31:59.700633729Z'
updated: '2026-12-08T14:31:59.700633729Z'
tags:
- deferral
acceptance:
- title: '`status` and `update --status` refuse a target that is not listed in `:statuses` with an `invalid_argument` error naming the allowed statuses, and nothing is written'
  done: false
- title: With deferral off, `status <id> deferred` and `update --status deferred` are refused; the regression test in test/knot/defer_test.clj asserts the refusal instead of the write
  done: false
- title: A ticket already in an unlisted status can still be moved to a listed one, and `knot check` keeps reporting `invalid_status` for hand edits
  done: false
- title: The help `:notes` of `status` and `update`, the `invalid_argument` row in the skill's json.md, and the installed skill copy change in the same commit
  done: false
---

## Description

`knot status <id> <s>` and `knot update --status <s>` write any status string. Only `knot check` notices afterwards, as `invalid_status`. The landing of kno-01m9axdf2et0 (e1bcea5) found this: its door sweep assumed `status <id> deferred` with deferral off was refused as an invalid status, but the write goes through, and test/knot/defer_test.clj asserts that it does.

Refuse the write at the transition instead, so a typo or a status from another project's config can't land in a ticket file.
