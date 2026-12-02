# Creator delivery addresses (G-X1), for ops

A creator's street address is personal data that Loofie shares with one brand, for one job, to post one product.
Backend B keeps it sealed (encrypted) and shows it as little as it can.

## How it works

| Step | Who sees what |
|---|---|
| Invited: the creator gives her address (or her saved one) and agrees to share it with that brand | Only her |
| She accepts (refused until she has given it, on any job with a product) | — |
| Waiting for "Shipped" | Brand: city, state, PIN on the delivery screen; the full address (name, phone, street) through **Reveal**, every reveal recorded |
| Shipped | Brand: city, state, PIN only |
| Lost or damaged parcel waiting for a reship | Brand: Reveal works again |
| She leaves the job (declined, replaced, withdrew, released) | Her address for that job is wiped at once |
| Product received | Kept 30 days (damage reports, late disputes), then wiped |
| Job ends without delivery (refund, cancellation) | Wiped on the next sweep (within 30 minutes) |
| She deletes her account | Saved address and every job copy wiped |

The address never goes into a notice, an event for Backend A, the audit log or the app log. Each test run checks
this.

## Reading an address (lost-parcel disputes)

`GET /api/core/ops/jobs/{jobId}/delivery-address?reason=...` (reason at least 5 characters) returns the current
creator's address for the job, if it has not been wiped. Each read is in the audit log as `ADDRESS_VIEWED_BY_OPS`
with your reason; brand reveals are `ADDRESS_VIEWED`.

Do not copy an address into a ticket, a spreadsheet or a chat. If a courier needs it, the brand reveals it.

## If the creator gave a wrong address after the product shipped

She cannot change it in the app once the parcel is on its way. Ask the brand to contact the courier, or wait for the
delivery issue: a lost or damaged parcel puts the job in `DELIVERY_ISSUE`, where she can correct the address and the
brand can see it again for the reship.

## Pilot

Until the app screens exist, pass the address to the brand on WhatsApp only with the creator's written OK, as the
product docs say.

## Production key

Addresses are sealed with `LOOFIE_ADDRESS_KEY` (base64 of 32 bytes, with `LOOFIE_ADDRESS_KEY_ID`, default `k1`).
Production does not start without it. Losing the key makes every stored address unreadable, so keep it in the
secrets store with the others and back it up there. Rotating it needs a re-seal step that is not built yet: until
then, keep one key.
