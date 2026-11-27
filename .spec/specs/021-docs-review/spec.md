# 021 Docs review against their anchors

Status: draft, a collection of ideas; not reviewed.

## Goal

Review the user docs, the PRFAQ and the README against the semantic anchors that `D-239` names for them, and change them where they fall short, so each reader finds the page for their task, understands it on first reading and gets from it to what they need next.
The anchors are:

- Plain Language (ISO 24495) for the wording of the user docs;
- Every Page is Page One (Mark Baker) for the pages of the user docs and their navigation;
- Working Backwards (Amazon) for the PRFAQ;
- the Inverted Pyramid Style for the README.

This goes with the move of the docs to Antora ([010](../010-public/spec.md)), whose pages and navigation make Every Page is Page One simpler to apply; whether the review comes before, with or after the move is for the plan.
It changes no code of Switchyard.

Personas: all readers of the user docs in [personas](../../personas.md), first the administrator new to Switchyard, who arrives from a search, and the on-call SRE, who arrives from an alert or a runbook entry under time pressure; the community evangelist for the PRFAQ and the README.

## Scope

In scope: the README, `docs/prfaq.md`, `docs/operations.md`, `docs/applications.md`, `docs/sandbox.md`, `docs/reference.md`, `docs/architecture.md`, `docs/feedback.md`, `docs/threat-model.md` and the release notes, and the links between them.

Out of scope:

- The slides, which name their own structure ([020](../020-slides/spec.md)).
- The developer guide in `docs/development/` and `.spec/`, which serve contributors and agents ([014](../014-developer-guide/spec.md)); whether Plain Language applies to them too is an open question.
- The conversion to AsciiDoc and the publishing with Antora, which stay in [010](../010-public/spec.md).
- Changes of what the docs say about Switchyard's behaviour; the review changes how they say it.

## Every Page is Page One

Mark Baker, "Every Page is Page One: Topic-Based Writing for Technical Communication and the Web" (XML Press, 2013); outline at <https://everypageispageone.com/the-book/>.
The anchor is more than its slogan; its parts, and what each means for Switchyard's docs:

| Concept | What it says | For Switchyard's docs |
|---|---|---|
| Information foraging | Readers follow the scent of information from a search or a link, pick what looks closest to their need, and leave when the scent fades. | An operator comes from a search, an alert or a runbook entry, not from the README; each section's title and first sentence carry the scent. |
| Pages, not sites | Readers arrive at a page, not at the docs, and judge it on its own. | A section that a link or a search leads to is the page the reader sees, even inside the long operations guide. |
| Seven characteristics | A page is self-contained, has a specific and limited purpose, conforms to a type, establishes its context, assumes the reader is qualified, stays on one level and links richly. | The checklist each page is reviewed against. |
| Presentational, not building blocks | A topic is written to be read as it stands, not assembled from fragments into a book. | No section relies on the one before it; a long page is a set of pages that share a file. |
| Types from the subject | Each kind of subject gets its own type, not the generic concept, task and reference. | A runbook entry, an option's entry, a step of the cutover, a limitation, a persona's guide, each with its own template. |
| The qualified reader | A page assumes what its reader knows and links to the rest, rather than explaining everything. | Each guide states once what it assumes, such as running Keycloak with a database and a load balancer. |
| The reader's curriculum | Readers choose their own order; no fixed reading order is imposed. | Pages do not say "as explained above"; they link. |
| Bottom-up architecture | Pages link along subject affinities, up, down and sideways; every page is a hub; tables of contents don't scale. | The README and each guide's overview are hubs; each page links up to its hub, sideways to related subjects and down to details. |
| Big-picture and pathfinder topics | The overview and the way through are pages of their own, not carried by a book's order. | The architecture guide's overview is the big picture; the operations guide's checklist is the pathfinder. |
| Workflow topics | A sequence of tasks is a page that links down to each task. | The checklist links down to install, the freeze, the cutover and after the upgrade. |
| Reuse by linking | Reuse is a link to one page, not a copy of its text. | `R-DOC-14`'s one reference page; repeated text becomes a link. |
| Minimalism | Its roots in John Carroll's minimalism: action first, support for error recognition and recovery, readers who start doing before reading. | The runbook leads with symptom and action; each task says how to tell it worked and what to do when it did not. |
| Structured writing | Each type has a structure and metadata, so tools can check it and build the links. | Templates per type now; with Antora, attributes and tags that build the hubs. |
| EPPO, but not for everything | Long-form content that is read from the top still has its place. | The PRFAQ and the slides stay outside it (`D-239`). |

Why not Diátaxis (`D-239`): it sorts pages into tutorials, how-to guides, reference and explanation and keeps explanation out of a how-to guide, while `R-DOC-13` keeps the concepts and reasons a task needs on its page, and Baker's types follow the subject rather than four generic kinds.

The anchor is not in the Semantic Anchors catalog yet; it was proposed as LLM-Coding/Semantic-Anchors#939, so the docs name its parts rather than rely on a model knowing it.

## Today

- `R-DOC-13` organizes the user docs by the tasks of each persona, with their point first, and `R-DOC-14` keeps one reference page; together they are Every Page is Page One without its name.
- The operations guide is one page of about 1,700 lines with 20 sections, from how Switchyard works to the cutover, the runbook, the metrics and what users notice; a search or a link leads into a section, which then is the page the reader sees.
- The README is the hub: it links to the guides and the PRFAQ, but the guides link back to it and to each other unevenly.
- The architecture guide's overview is the big picture, and the operations guide's checklist is the workflow that links down to its tasks.
- No rule covered the wording before `D-239`, and no review has checked the docs against it.

## Ideas

### Plain Language

- Each page or section that a link or a search leads to SHALL let its reader find what they need, understand it and use it, which is ISO 24495's test: the point first, short sentences, the words the reader uses, active voice, and terms of Keycloak and Switchyard defined at their first use on the page or linked to their definition.
- The review SHALL check each section against a short checklist derived from ISO 24495, kept in the developer guide, so later changes keep to it.
- A linter for wording, such as Vale with a plain-language style, may check sentence length and words to avoid; alternative: the review only, as the docs have no automated test apart from links and Markdown (`A-62`, `C-15`).

### Every Page is Page One

- Each page, or each section that a link or a search leads to, SHALL have Baker's seven characteristics.
- The types SHALL follow the subject, as in the table above, and each type has a short template in the developer guide, so a new page of a type looks like the others.
- The docs SHALL be navigated bottom-up: hub pages link down to the pages for each task, and each page links up to its hub, sideways to related subjects and down to the details.
- The big picture and each workflow SHALL be pages of their own that the hubs link to, rather than meaning carried by the order of a long page.
- Reuse SHALL be a link, not a copy; the review lists text repeated across pages and replaces it with links.
- Each task SHALL say how to tell it worked and what to do when it did not, as minimalism asks.
- The operations guide may split into pages by subject, such as install, the freeze, the cutover, the runbook, metrics and tracing, once Antora gives each page its navigation; until then, each section stands on its own.
- With Antora, each page may carry its type and subjects as attributes, so the hubs' lists of links are built rather than kept by hand.

### The PRFAQ and the README

- The PRFAQ SHALL follow Working Backwards: a press release of one page from the customer's view, with the problem, the solution, a quote and how to start, then the external FAQ for users and the internal FAQ for the maintainers, with the hard questions answered rather than left out.
  Whether the internal FAQ stays in the public PRFAQ is for [010](../010-public/spec.md)'s public part of the PRFAQ.
- The README SHALL follow the Inverted Pyramid Style: what Switchyard is and why it matters in its first lines, then how to try it, then the status and the limitations, then the links to learn more, so a reader who stops after any section has the most important part.
- Both stay outside Every Page is Page One, as they are long-form texts read from the top (`D-239`).

### How the review runs

- One pass per page, each a task of its own, with the page's persona reading along, so a change of wording does not hide in a change of structure.
- The review records what it changes in the release notes only where an operator notices it, such as a page that moved.
- The findings that the anchors do not cover, such as a missing task, go to the feedback page or a spec of their own, not into this review.

## Open questions

- Whether Plain Language also applies to the developer guide and `.spec/`, whose readers are contributors and agents.
- Whether a linter for wording is worth its upkeep and its false positives.
- Whether the operations guide splits into pages before the move to Antora, with Markdown links, or only with it.
