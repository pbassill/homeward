package io.github.pbassill.homeward.parent.internet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.web.CategorySite
import io.github.pbassill.homeward.core.web.DomainProblem
import io.github.pbassill.homeward.core.web.DomainResult
import io.github.pbassill.homeward.core.web.Domains
import io.github.pbassill.homeward.core.web.SiteCategories
import io.github.pbassill.homeward.core.web.SiteCategory
import io.github.pbassill.homeward.core.web.WebAllowList
import io.github.pbassill.homeward.core.web.WebAllowListBuilder
import io.github.pbassill.homeward.parent.CheckRow
import io.github.pbassill.homeward.parent.SwitchRow
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SectionTitle

/** Which websites the child's browser may open. Anything not listed here is blocked. */
@Composable
fun SitesScreen(navigator: Navigator) {
    Page(stringResource(R.string.parent_sites_title)) {
        EditRules(
            navigator.argument,
            "sites",
            { into, from ->
                into.copy(
                    categories = from.categories, allowDomains = from.allowDomains,
                    blockDomains = from.blockDomains, strictDns = from.strictDns,
                )
            },
        ) { draft ->
            val policy = draft.policy
            Body(stringResource(R.string.parent_sites_text))
            Categories(policy) { draft.policy = policy.copy(categories = it) }
            SiteList(
                stringResource(R.string.parent_sites_extra), stringResource(R.string.parent_sites_extra_text),
                policy.allowDomains, onChange = { draft.policy = policy.copy(allowDomains = it) },
            )
            SiteList(
                stringResource(R.string.parent_sites_blocked), stringResource(R.string.parent_sites_blocked_text),
                policy.blockDomains, onChange = { draft.policy = policy.copy(blockDomains = it) },
            )
            SectionTitle(stringResource(R.string.parent_strict_title))
            Notice(stringResource(R.string.parent_strict_text), NoticeKind.PROBLEM)
            SwitchRow(stringResource(R.string.parent_strict_switch), policy.strictDns) { draft.policy = policy.copy(strictDns = it) }
            Total(policy)
        }
    }
}

@Composable
private fun Categories(policy: Policy, onChange: (List<String>) -> Unit) {
    val all = SiteCategories.builtIn
    SectionTitle(stringResource(R.string.parent_sites_categories))
    if (all.sites.any { !it.reviewed }) Notice(stringResource(R.string.parent_sites_unreviewed), NoticeKind.PROBLEM)
    all.categories.forEach { category ->
        CategoryCard(category, all.sitesIn(category.id), category.id in policy.categories) { on ->
            onChange(if (on) policy.categories + category.id else policy.categories - category.id)
        }
    }
    // Chosen on a phone with a newer version of the app. Say so, and leave it alone unless the parent takes it out.
    policy.categories.filterNot(all::has).forEach { unknown ->
        Notice(stringResource(R.string.parent_sites_unknown_category, unknown))
        SecondaryButton(stringResource(R.string.remove), { onChange(policy.categories - unknown) }, danger = true)
    }
}

@Composable
private fun CategoryCard(category: SiteCategory, sites: List<CategorySite>, on: Boolean, onChange: (Boolean) -> Unit) {
    var open by remember(category.id) { mutableStateOf(false) }
    val unreviewed = sites.count { !it.reviewed }
    Card {
        Column(Modifier.padding(12.dp), Arrangement.spacedBy(4.dp)) {
            CheckRow(category.title, on, onChange)
            Body(
                pluralStringResource(R.plurals.parent_sites_count, sites.size, sites.size) +
                    if (unreviewed > 0) " " + pluralStringResource(R.plurals.parent_sites_not_checked, unreviewed, unreviewed) else "",
            )
            TextButton({ open = !open }) {
                Text(stringResource(if (open) R.string.parent_sites_hide else R.string.parent_sites_show))
            }
            if (open) sites.forEach { site -> Body(siteText(site)) }
        }
    }
}

@Composable
private fun siteText(site: CategorySite): String {
    val label = if (site.reviewed) {
        stringResource(R.string.parent_site_reviewed, site.reviewer.orEmpty(), site.reviewedOn.orEmpty())
    } else {
        stringResource(R.string.parent_site_unreviewed)
    }
    return stringResource(R.string.parent_site_line, site.host, site.reason, label)
}

@Composable
private fun SiteList(title: String, text: String, sites: List<String>, onChange: (List<String>) -> Unit) {
    var typed by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<Int?>(null) }
    SectionTitle(title)
    Body(text)
    sites.forEach { site ->
        val bad = Domains.parseEntry(site) as? DomainResult.Bad
        Body(site)
        if (bad != null) Notice(stringResource(textFor(bad.problem)), NoticeKind.PROBLEM)
        SecondaryButton(stringResource(R.string.parent_sites_remove, site), { onChange(sites - site) }, danger = true)
    }
    OutlinedTextField(
        typed,
        {
            typed = it
            problem = null
        },
        Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.parent_sites_field)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        isError = problem != null,
        singleLine = true,
    )
    problem?.let { Notice(stringResource(it), NoticeKind.PROBLEM) }
    SecondaryButton(
        stringResource(R.string.parent_sites_add),
        {
            when (val result = Domains.parseEntry(typed)) {
                is DomainResult.Bad -> problem = textFor(result.problem)
                is DomainResult.Ok -> {
                    if (result.domain in sites) problem = R.string.parent_site_already else onChange((sites + result.domain).sorted())
                    if (problem == null) typed = ""
                }
            }
        },
    )
}

@Composable
private fun Total(policy: Policy) {
    val result = remember(policy) { WebAllowListBuilder.build(policy, SiteCategories.builtIn) }
    if (result.list == null) {
        Notice(stringResource(R.string.parent_sites_too_many, result.size, WebAllowList.MAX_ENTRIES), NoticeKind.PROBLEM)
    } else {
        Body(stringResource(R.string.parent_sites_total, result.size, WebAllowList.MAX_ENTRIES))
    }
}

private fun textFor(problem: DomainProblem): Int = when (problem) {
    DomainProblem.EMPTY -> R.string.parent_site_empty
    DomainProblem.NOT_A_DOMAIN -> R.string.parent_site_not_domain
    DomainProblem.IP_ADDRESS -> R.string.parent_site_ip
    DomainProblem.COVERS_MANY_SITES -> R.string.parent_site_covers_many
}
