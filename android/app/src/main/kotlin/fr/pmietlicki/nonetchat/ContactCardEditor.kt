package fr.pmietlicki.nonetchat

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName

/** Hand the selected fields to the contact editor for the user's save gesture. */
internal object ContactCardEditor {
    fun present(host: Activity, arguments: Any?, requestCode: Int): Boolean {
        if (host.isFinishing || host.isDestroyed || !host.hasWindowFocus()) return false
        val data = arguments as? Map<*, *> ?: return false
        fun text(key: String, limit: Int): String? = (data[key] as? String)
            ?.takeIf { it.toByteArray(Charsets.UTF_8).size <= limit }
        fun values(key: String, limit: Int): List<String>? {
            val items = data[key] as? List<*> ?: return null
            if (items.size > 5) return null
            return items.map { item ->
                val value = item as? String ?: return null
                if (value.isBlank() || value.toByteArray(Charsets.UTF_8).size > limit) return null
                value
            }
        }
        val display = text("displayName", 192) ?: return false
        val given = text("givenName", 192) ?: return false
        val family = text("familyName", 192) ?: return false
        val fallback = text("fallbackName", 192) ?: return false
        val phones = values("phones", 40) ?: return false
        val emails = values("emails", 254) ?: return false
        val organization = text("organization", 192) ?: return false
        val note = text("note", 512) ?: return false
        val fullName = display.ifBlank { listOf(given, family).filter { it.isNotBlank() }.joinToString(" ") }
        val name = fullName.ifBlank { fallback }
        if (name.isBlank()) return false
        val rows = arrayListOf<ContentValues>()
        rows.add(ContentValues().apply {
            put(ContactsContract.Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
            put(StructuredName.DISPLAY_NAME, name)
            if (given.isNotBlank()) put(StructuredName.GIVEN_NAME, given)
            if (family.isNotBlank()) put(StructuredName.FAMILY_NAME, family)
        })
        fun add(mime: String, field: String, value: String) {
            if (value.isBlank()) return
            rows.add(ContentValues().apply {
                put(ContactsContract.Data.MIMETYPE, mime)
                put(field, value)
            })
        }
        phones.forEach { add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER, it) }
        emails.forEach { add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS, it) }
        if (given.isNotBlank() || family.isNotBlank()) {
            add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME, display)
        }
        add(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY, organization)
        add(Note.CONTENT_ITEM_TYPE, Note.NOTE, note)
        if (host.isFinishing || host.isDestroyed || !host.hasWindowFocus()) return false
        return try {
            host.startActivityForResult(Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI).apply {
                putParcelableArrayListExtra(ContactsContract.Intents.Insert.DATA, rows)
            }, requestCode)
            true
        } catch (_: RuntimeException) {
            false
        }
    }
}
