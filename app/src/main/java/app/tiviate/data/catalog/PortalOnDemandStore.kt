package app.tiviate.data.catalog

/** Legacy per-playlist opt-ins are ignored. Retain the kind for deletion/backup cleanup only.
 * Missing global DataStore policy defaults to true, including upgrades and old backups.
 */
internal object PortalOnDemandStore {
    const val KIND = "portal-on-demand-v1"
}
