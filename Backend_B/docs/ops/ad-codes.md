# Partnership ad codes and ad rights (F13), for ops

When a brief includes ad rights (30, 60 or 90 days), the brand's approval starts a **licence**: the brand may run the
video as a partnership ad until the end date. The creator must give the brand her **partnership ad code** from
Instagram. Backend B stores the code, shows the dates to both sides, and reminds them.

## What happens on its own

| When | Who is told | Notice kind |
|---|---|---|
| Approval | creator: "paste your ad code" (due in 2 working days) | `AD_CODE_REQUESTED` |
| Code pasted (or replaced) | brand | `AD_CODE_SAVED` |
| Code still missing after 2 working days | creator again, and ops (once) | `AD_CODE_OVERDUE`, `AD_CODE_MISSING` |
| 7 days before the end | brand (with "extend?") and creator | `AD_RIGHTS_EXPIRING` |
| The end | brand: stop new ads with this video; creator: you may turn the code off | `AD_RIGHTS_ENDED` |
| 30 days after the end | nobody: the code is removed (with the videos) | — |

Turning a code off in Instagram **does not stop ads already running**. So the end of a licence is a contractual
promise, not a switch: the notices are the record that the brand was told.

## The missing-code queue

`GET /api/core/ops/ad-rights/missing-codes` lists running licences without a code, most overdue first (`overdue`,
`chased`). The overview shows the count as `queues.adCodesOverdue`.

For each one: message the creator (pilot: WhatsApp). If she sends the code to you instead of pasting it:

`PUT /api/core/ops/jobs/{jobId}/ad-rights/code` with `{"code": "...", "reason": "creator sent it on WhatsApp"}`.

The reason is kept in the audit log (`AD_CODE_SET_BY_OPS`); the code itself is never written to any log.

## Looking at one job

`GET /api/core/ops/jobs/{jobId}/ad-rights`: dates, periods, whether a code is saved and by whom (CREATOR or OPS), when
each notice went out, extension requests. Ops does not see the code itself; the brand reveals it, and every reveal
is in the audit log (`AD_CODE_REVEALED`).

## Extensions (G-B10)

A brand admin can ask for 30, 60 or 90 more days while the licence runs. Price: the creator's share is 30% of her job
fee per 30 days (setting `loofie.ad-rights.extension-percent-per-30-days`), plus Loofie's 15% fee; GST is on the
invoice. You get `AD_RIGHTS_EXTENSION_REQUESTED` with the amounts.

**Pilot:** invoice it by hand. Backend A's checkout (F4) will invoice it later. Once the money is in, the payment fact
is applied in the service (`AdRightsService.extensionPaid`): there is no HTTP route for payment facts, the same as
for orders. Then the new period starts where the old one ends, the videos are kept longer, and the creator is told
her share. **Paying her share is F8 (not built: waits for the CA).** Until then, pay it by hand from the extension's
`creatorSharePaise`.

An unpaid request expires when the licence ends; a payment that arrives after that is refused and must be refunded.

## When the creator deletes her account

A running licence keeps its code until the end (the brand paid for it), then the code is removed at once instead of 30
days later. No extension can be asked for any more.

## How the creator makes a code (decided 2026-12-03)

Instagram makes a code from a **post on the creator's own account**. The standard: she posts the video, makes the
code, then archives the post. If she cannot make a code (no Creator or Business account), the brand may use
Instagram's account-level permission instead: then remind her to revoke it when the licence ends, because that
permission covers her whole handle, not one video. Until the real test is done (open ask #48: does the code work
after archiving, does it last 60 or 180 days?), do not promise brands a timeline beyond the 2 working days.
