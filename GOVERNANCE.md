# Governance

How Black Marlin is run, who decides, and how to take on more of it.

## Roles

| Role | Who | What they do |
| --- | --- | --- |
| **Contributor** | Anyone who opens an issue, a discussion or a pull request | Report, suggest, fix, document. No permission needed |
| **Triager** | Contributors invited after helping in issues and discussions | Label, close, assign and reproduce issues |
| **Maintainer** | Contributors invited after sustained, careful work | Review and merge pull requests, usually for one area, and take part in decisions |
| **Lead** | Shadrach Adamu (SAULTECH SOLUTION NIG LTD) | Final say when maintainers disagree, releases, the project's accounts and keys |

Maintainers are listed in [MAINTAINERS.md](MAINTAINERS.md), with the areas they own in
[.github/CODEOWNERS](.github/CODEOWNERS).

## Becoming a triager or maintainer

There's no application form. Maintainers invite people whose work they've seen, and say why in
the invitation. What they look for:

- **Triager:** a few weeks of useful answers in issues and discussions, and good judgement about
  what's a bug and what isn't.
- **Maintainer:** about ten meaningful pull requests merged over two or three months, reviews of
  other people's pull requests, and changes that follow the rules in
  [CONTRIBUTING.md](CONTRIBUTING.md) and [AGENTS.md](AGENTS.md) without being reminded: final Java
  features only, no reflection in wiring, error messages that name the fix, an ADR for a change in
  behaviour.

If you'd like to work towards either, say so in a discussion; a maintainer will suggest issues
that build up to it.

## How decisions are made

- **Most changes:** a pull request with passing checks and a maintainer's approval. Changes to an
  area with an owner in CODEOWNERS need that owner's approval.
- **Changes in behaviour:** an ADR in `docs/adr`, proposed in a pull request and open for comments
  for at least a week before it's accepted. Anyone can comment.
- **Disagreements:** maintainers try to agree. If they can't, the lead decides and writes the
  reason in the ADR or the pull request.

## Releases

Maintainers propose what goes into a release in its milestone. The lead, or a maintainer the
lead names, approves the release in the protected `release` environment. See
[RELEASING.md](RELEASING.md).

## Stepping down

A maintainer who is inactive for six months moves to emeritus and keeps the credit. Coming back
is a message away. The lead can remove access for a breach of the
[code of conduct](CODE_OF_CONDUCT.md).

## Changing this document

Like an ADR: a pull request, open for a week, approved by the lead.
