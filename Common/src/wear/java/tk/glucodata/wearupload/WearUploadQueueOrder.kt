package tk.glucodata.wearupload

/** Deliver the newest unconfirmed reading before older retries, even after a long outage. */
internal object WearUploadQueueOrder {
    private const val LAST_SENT = "COALESCE((SELECT sent_ms FROM delivery WHERE delivery.session=queue.session),0)"
    const val NEXT_POINT_SQL = "SELECT identifier, sample_ms, payload FROM queue WHERE session=? " +
        "ORDER BY CASE WHEN sample_ms > $LAST_SENT THEN 0 ELSE 1 END, " +
        "CASE WHEN sample_ms > $LAST_SENT THEN -sample_ms ELSE sample_ms END, identifier LIMIT 1"
}
