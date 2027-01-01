package app.rawline.mobile.ui

import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.TextView
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
import androidx.recyclerview.widget.RecyclerView

/** Shared palette for the settings root and every existing preference screen. */
object MobileSettingsStyle {
    private val styledRoots=java.util.WeakHashMap<View,Boolean>()
    /** A fixed colour would hide that a row is disabled (a dependency that is off); the framework sets the views' enabled state. */
    private fun dimmedWhenDisabled(color: Int) = android.content.res.ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(androidx.core.graphics.ColorUtils.setAlphaComponent(color, 0x61), color))
    /** Throne's preference lists are the stock ones: only what the rows need to work is added. */
    private fun throne(fragment: PreferenceFragmentCompat) {
        fun walk(group: androidx.preference.PreferenceGroup) {
            for (i in 0 until group.preferenceCount) {
                val preference = group.getPreference(i)
                if (preference is androidx.preference.DialogPreference && preference.dialogTitle.isNullOrBlank()) preference.dialogTitle = preference.title
                if (preference !is PreferenceCategory && preference.widgetLayoutResource == app.rawline.mobile.R.layout.qmobile_preference_arrow) {
                    preference.widgetLayoutResource = 0
                }
                preference.isSingleLineTitle = false
                if (preference is androidx.preference.PreferenceGroup) walk(preference)
            }
        }
        fragment.preferenceScreen?.let(::walk)
        val list = fragment.listView
        fun copyButton(view: View) {
            val position = list.getChildAdapterPosition(view)
            val preference = if (position == RecyclerView.NO_POSITION) null else (list.adapter as? PreferenceGroupAdapter)?.getItem(position)
            if (preference != null) MobileSelector.bind(preference, view)
            view.findViewWithTag<View>("socks-copy")?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
            val value = when (preference?.key) {
                "inbound_user" -> ({ app.rawline.mobile.database.DataStore.inboundUser })
                "inbound_pass" -> ({ app.rawline.mobile.database.DataStore.inboundPass })
                else -> return
            }
            val frame = view.findViewById<android.view.ViewGroup>(android.R.id.widget_frame) ?: return
            frame.visibility = View.VISIBLE
            frame.addView(android.widget.ImageButton(list.context).apply {
                tag = "socks-copy"
                contentDescription = list.context.getString(app.rawline.mobile.R.string.action_copy)
                setImageResource(app.rawline.mobile.R.drawable.ic_mobile_clipboard)
                imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.muted)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { app.rawline.mobile.SagerNet.trySetPrimaryClip(value()) }
            }, android.view.ViewGroup.LayoutParams(-2, -2))
        }
        list.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) = copyButton(view)
            override fun onChildViewDetachedFromWindow(view: View) {}
        })
    }

    fun apply(fragment: PreferenceFragmentCompat, root: View) {
        if(styledRoots.put(root,true)==true) return
        // Keep the old screen consistent until theme recreation replaces every row.
        val background=MobilePalette.screen
        val surface=MobilePalette.surface
        val textColor=MobilePalette.text
        val muted=MobilePalette.muted
        val accent=MobilePalette.accent(root.context)
        fun compact(group: androidx.preference.PreferenceGroup) {
            for (i in 0 until group.preferenceCount) {
                val preference = group.getPreference(i)
                if (preference is androidx.preference.DialogPreference && preference.dialogTitle.isNullOrBlank()) {
                    preference.dialogTitle = preference.title
                }
                if (preference is androidx.preference.EditTextPreference) {
                    preference.positiveButtonText = fragment.getString(android.R.string.ok)
                    preference.negativeButtonText = fragment.getString(android.R.string.cancel)
                }
                if(fragment is SettingsPreferenceFragment && preference !is PreferenceCategory) {
                    val icon=when {
                        preference.key=="qmobileLogs" -> app.rawline.mobile.R.drawable.ic_mobile_logs
                        preference.key=="qmobileAccountLab" -> app.rawline.mobile.R.drawable.ic_mobile_max
                        preference.key=="qmobileVkRelay" -> app.rawline.mobile.R.drawable.ic_mobile_server
                        preference.key=="qmobileTun" -> app.rawline.mobile.R.drawable.ic_mobile_tun
                        preference.key=="qmobileCore" -> app.rawline.mobile.R.drawable.ic_mobile_core
                        preference.key=="settingsBackup" -> app.rawline.mobile.R.drawable.ic_mobile_backup
                        preference.fragment?.contains("UpdateSettings")==true -> app.rawline.mobile.R.drawable.ic_mobile_update
                        preference.fragment?.contains("Appearance")==true -> app.rawline.mobile.R.drawable.ic_mobile_style
                        preference.fragment?.contains("Testing")==true -> app.rawline.mobile.R.drawable.ic_mobile_test
                        preference.key=="qmobileRouting" -> app.rawline.mobile.R.drawable.ic_mobile_route
                        preference.fragment?.contains("Dns")==true -> app.rawline.mobile.R.drawable.ic_mobile_globe
                        preference.fragment?.contains("Subscription")==true -> app.rawline.mobile.R.drawable.ic_mobile_subscriptions
                        preference.key=="qmobileUpdate" -> app.rawline.mobile.R.drawable.ic_mobile_refresh
                        else -> app.rawline.mobile.R.drawable.ic_mobile_settings
                    }
                    preference.setIcon(icon)
                }
                preference.isIconSpaceReserved = preference !is PreferenceCategory && preference.icon != null
                // Preference rebinds a long title to one line; every settings row wraps instead.
                preference.isSingleLineTitle = false
                if (preference is androidx.preference.PreferenceGroup) compact(preference)
            }
        }
        if (MobileStyle.throne) return throne(fragment)
        // A screen restored after rotation before its data loaded has no preferences yet; the reloaded one is styled.
        fragment.preferenceScreen?.let(::compact)
        root.setBackgroundColor(background)
        val list=fragment.listView
        fragment.setDivider(null)
        fragment.setDividerHeight(0)
        list.isVerticalScrollBarEnabled=false
        list.itemAnimator=null
        // Rows scrolled off keep their views: coming back binds nothing and inflates nothing.
        list.setItemViewCacheSize(24)
        list.setBackgroundColor(background)
        val density=list.resources.displayMetrics.density
        list.setPadding((16*density).toInt(), (4*density).toInt(), (16*density).toInt(), (16*density).toInt())
        list.clipToPadding=false
        // One entrance when a settings screen opens, rows rising in turn.
        list.addItemDecoration(object: RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: android.graphics.Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                val position=parent.getChildAdapterPosition(view)
                val pref = if (position >= 0) (parent.adapter as? PreferenceGroupAdapter)?.getItem(position) else null
                val category = pref is PreferenceCategory
                val note = !category && pref?.isSelectable == false && pref.widgetLayoutResource == 0 && pref.icon == null
                outRect.top = if (category && position > 0) (8 * density).toInt() else 0
                outRect.bottom = ((when {
                    category -> 2
                    note -> 6
                    else -> 5
                }) * density).toInt()
            }
        })
        val styledBackgrounds = java.util.WeakHashMap<View, android.graphics.drawable.Drawable>()
        val styledKeys = java.util.WeakHashMap<View, String?>()
        fun style(view: View) {
            val position=list.getChildAdapterPosition(view)
            if(position==RecyclerView.NO_POSITION) return
            val preference=(list.adapter as? PreferenceGroupAdapter)?.getItem(position)
            val oldKey=styledKeys[view]
            if (view.background != null && styledBackgrounds[view] === view.background && oldKey == preference?.key) return
            if(preference != null) MobileSelector.bind(preference,view)
            val category=preference is PreferenceCategory
            val plain=preference?.key == RelayImportDefaultsFragment.RESET_KEY || preference?.key == "warpVirtualGroup"
            val note=!category && preference?.isSelectable==false && preference.widgetLayoutResource==0 && preference.icon==null
            val iconFrame=view.findViewById<View>(androidx.preference.R.id.icon_frame)
            iconFrame?.visibility=if(!category && preference?.icon!=null) View.VISIBLE else View.GONE
            // Only change the view here: preference setters notify the adapter while
            // onChildViewAttachedToWindow can still be inside RecyclerView layout.
            val warning=preference?.key == "updateCurrentVersion" || preference?.key == "sharingInstructions" || preference?.key == "vkRelayAutoWarning" || preference?.key == "providerJsonWarning" || preference?.key?.startsWith("providerWarning") == true
            if(category || note) {
                view.minimumHeight=0
                // A note's text starts where the headings do, not at the edge of the cards.
                val side = (16 * density).toInt()
                view.setPaddingRelative(side, (2 * density).toInt(), side, (2 * density).toInt())
                if (category) {
                    (view.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                        if (lp.topMargin != 0) {
                            lp.topMargin = 0
                            view.layoutParams = lp
                        }
                    }
                    view.findViewById<TextView>(android.R.id.title)?.let { titleView ->
                        titleView.setPaddingRelative(titleView.paddingStart, 0, titleView.paddingEnd, 0)
                        (titleView.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                            if (lp.topMargin != 0) {
                                lp.topMargin = 0
                                titleView.layoutParams = lp
                            }
                        }
                    }
                }
            } else {
                view.minimumHeight=(56*density).toInt()
                view.setPaddingRelative((14*density).toInt(),(8*density).toInt(),(12*density).toInt(),(8*density).toInt())
            }
            val oldCopy=view.findViewWithTag<View>("socks-copy")
            (oldCopy?.parent as? android.view.ViewGroup)?.removeView(oldCopy)
            if(preference?.key in listOf("inbound_user","inbound_pass")) {
                val container=view as? android.view.ViewGroup
                if(container!=null && container.findViewWithTag<View>("socks-copy")==null) {
                    val widget=container.findViewById<android.view.ViewGroup>(android.R.id.widget_frame)
                    widget?.visibility=View.VISIBLE
                    widget?.addView(android.widget.ImageButton(list.context).apply {
                        tag="socks-copy";contentDescription=list.context.getString(app.rawline.mobile.R.string.action_copy)
                        setImageResource(app.rawline.mobile.R.drawable.ic_mobile_clipboard)
                        imageTintList=if((preference?.key == "vkRelayAccount" && preference.icon is androidx.core.graphics.drawable.RoundedBitmapDrawable) || preference?.key?.startsWith("warpProfile") == true) null else dimmedWhenDisabled(accent)
                        setBackgroundColor(Color.TRANSPARENT)
                        setOnClickListener {
                            val value=if(preference?.key=="inbound_user") app.rawline.mobile.database.DataStore.inboundUser else app.rawline.mobile.database.DataStore.inboundPass
                            app.rawline.mobile.SagerNet.trySetPrimaryClip(value)
                        }
                    },android.view.ViewGroup.LayoutParams((40*density).toInt(),(40*density).toInt()))
                }
            }
            view.background=if(!category && !warning && !note && !plain) android.graphics.drawable.GradientDrawable().apply {
                val fill = when {
                    MobileStyle.pastel && MobilePalette.light -> Color.WHITE
                    MobileStyle.pastel -> Color.rgb(42, 36, 62)
                    MobilePalette.light -> Color.argb(215, 255, 255, 255)
                    MobileStyle.winter -> Color.argb(24, 255, 255, 255)
                    else -> Color.argb(20, 255, 255, 255)
                }
                setColor(fill)
                setStroke(maxOf(1, density.toInt()), MobilePalette.outline)
                cornerRadius=MobilePalette.rowDp*density
            } else android.graphics.drawable.GradientDrawable().apply {
                setColor(if(note || plain) Color.TRANSPARENT else if(category || warning) background else surface)
                cornerRadius=MobilePalette.rowDp*density
            }
            // The installed version is set apart from the update actions by a line above it.
            if(preference?.key == "updateCurrentVersion") view.background=android.graphics.drawable.LayerDrawable(arrayOf(view.background,
                android.graphics.drawable.ColorDrawable(MobilePalette.outline))).apply {
                setLayerHeight(1,maxOf(1,(density/2).toInt()));setLayerGravity(1,android.view.Gravity.TOP)
            }
            if(!category && !warning && !note) MobileFeedback.apply(view)
            styledBackgrounds[view] = view.background
            view.findViewById<android.widget.ImageView>(android.R.id.icon)?.apply {
                visibility=if(preference?.icon!=null) View.VISIBLE else View.GONE
                imageTintList=if((preference?.key == "vkRelayAccount" && preference.icon is androidx.core.graphics.drawable.RoundedBitmapDrawable) || preference?.key?.startsWith("warpProfile") == true) null
                    // A solid mark would stand out among the outlined icons.
                    else android.content.res.ColorStateList.valueOf(if(preference?.key?.startsWith("qmobileVk")==true && !MobileStyle.pastel) androidx.core.graphics.ColorUtils.blendARGB(MobilePalette.text,MobilePalette.muted,.5f) else accent)
                // Each icon in its own small plate.
                layoutParams=layoutParams.apply { width=(38*density).toInt(); height=(38*density).toInt() }
                setPadding((8*density).toInt(),(8*density).toInt(),(8*density).toInt(),(8*density).toInt())
                this.background=android.graphics.drawable.GradientDrawable().apply { setColor(MobilePalette.well); cornerRadius=12*density }
            }
            view.findViewById<TextView>(android.R.id.title)?.apply {
                setTextColor(dimmedWhenDisabled(if(category) muted else if(plain) accent else textColor))
                textSize=if(category) 14f else 16f
                setTypeface(typeface,Typeface.BOLD)
                isSingleLine=false;maxLines=Int.MAX_VALUE;ellipsize=null
            }
            view.findViewById<TextView>(android.R.id.summary)?.apply { setTextColor(dimmedWhenDisabled(muted));textSize=13f }
            if(preference?.key == "sharingAddresses") view.findViewById<TextView>(android.R.id.summary)?.apply {
                minLines=2; maxLines=2; ellipsize=android.text.TextUtils.TruncateAt.END
            } else if(oldKey == "sharingAddresses") view.findViewById<TextView>(android.R.id.summary)?.apply {
                minLines=0; maxLines=Int.MAX_VALUE; ellipsize=null
            }
            styledKeys[view]=preference?.key
        }
        list.addOnChildAttachStateChangeListener(object: RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view:View) { style(view) }
            override fun onChildViewDetachedFromWindow(view:View) {}
        })
        var restylePending = true
        fun restyle() { restylePending = true; list.invalidate() }
        list.adapter?.registerAdapterDataObserver(object: RecyclerView.AdapterDataObserver() {
            override fun onChanged() = restyle()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = restyle()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) = restyle()
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = restyle()
        })
        // A Preference rebind can restore its stock background without reattaching the row.
        // Restore the surface before drawing, including rows whose summaries arrive later.
        list.viewTreeObserver.addOnPreDrawListener {
            // Adapter updates can arrive in batches. Style once after rebinding,
            // instead of scanning every visible row on every scrolling frame.
            if (restylePending) {
                restylePending = false
                for (i in 0 until list.childCount) style(list.getChildAt(i))
            }
            true
        }
    }
}
