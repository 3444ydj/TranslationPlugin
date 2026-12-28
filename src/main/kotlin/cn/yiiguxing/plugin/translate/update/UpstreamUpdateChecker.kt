package cn.yiiguxing.plugin.translate.update

import cn.yiiguxing.plugin.translate.Settings
import cn.yiiguxing.plugin.translate.TranslationPlugin
import cn.yiiguxing.plugin.translate.activity.BaseStartupActivity
import cn.yiiguxing.plugin.translate.message
import cn.yiiguxing.plugin.translate.util.Http
import cn.yiiguxing.plugin.translate.util.d
import cn.yiiguxing.plugin.translate.util.w
import com.intellij.ide.BrowserUtil
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.Notification
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.Messages
import icons.TranslationIcons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 上游(官方仓库 YiiGuxing/TranslationPlugin)版本检查启动活动.
 *
 * <p>仅负责拉起 [UpstreamUpdateService] 周期调度(应用级服务懒加载, 需要显式触发实例化).
 */
class UpstreamUpdateChecker : BaseStartupActivity(true, false) {

    override suspend fun onRunActivity(project: Project) {
        service<UpstreamUpdateService>()
    }
}

/**
 * 上游(官方仓库 YiiGuxing/TranslationPlugin)版本周期检查服务.
 *
 * <p>fork 版使用了独立插件 id, IDE 不再与市场官方插件匹配, 因此收不到官方升级提示.
 * 本服务按设置面板配置的间隔轮询官方 GitHub 最新 Release, 与本地 fork 基线版本比较,
 * 发现官方有更新时弹通知, 提醒前往 GitHub 合并上游代码并重新发版.
 *
 * <p>约束与行为:
 * <ul>
 * <li>周期与开关读取自设置([Settings.upstreamUpdateCheckEnabled]/[Settings.upstreamUpdateCheckIntervalHours]),
 *     修改于下一个检测周期生效</li>
 * <li>版本比较只取稳定三元组(major.minor.patch), 忽略 SNAPSHOT 等预发布段,
 *     否则带预发布后缀的本地版本会永远被判定为落后</li>
 * <li>同一官方版本只通知一次, 记录于 PropertiesComponent</li>
 * <li>网络失败静默(仅记录日志), 不影响任何功能</li>
 * </ul>
 */
@Service(Service.Level.APP)
class UpstreamUpdateService(private val scope: CoroutineScope) {

    init {
        start()
    }

    /**
     * 立即执行一次上游检查(手动触发, 不受开关与间隔限制).
     *
     * @param onResult 在 EDT 上回调检测结果文案(最新版本/已是最新/失败原因),
     *                 调用方可传入父组件弹窗, 保证弹窗显示在已打开的设置对话框之上;
     *                 为 null 时以应用级弹窗展示
     */
    fun checkNow(onResult: ((String) -> Unit)? = null) {
        scope.launch(Dispatchers.IO) {
            val content = try {
                checkUpstreamUpdate(manual = true)
            } catch (e: Exception) {
                LOG.w("Upstream manual update check failed: ${e.message}")
                message("upstream.update.notification.failed", e.message ?: e.javaClass.simpleName)
            }
            if (content != null) {
                showResultDialog(content, onResult)
            }
        }
    }

    /**
     * 启动周期检查循环: 首次延迟后执行检查, 之后按当前设置的间隔循环.
     */
    private fun start() {
        scope.launch(Dispatchers.IO) {
            delay(INITIAL_DELAY_MILLIS)
            while (isActive) {
                val settings = Settings.getInstance()
                if (settings.upstreamUpdateCheckEnabled) {
                    try {
                        checkUpstreamUpdate()
                    } catch (e: Exception) {
                        LOG.w("Upstream update check failed: ${e.message}")
                    }
                } else {
                    LOG.d("Upstream update check disabled.")
                }

                delay(settings.upstreamUpdateCheckIntervalHours * 3_600_000L)
            }
        }
    }

    private fun checkUpstreamUpdate(manual: Boolean = false): String? {
        val tagName = fetchLatestTag()
        if (tagName.isNullOrBlank()) {
            LOG.d("Upstream update check: no release tag found.")
            return if (manual) {
                message("upstream.update.notification.failed", "no release tag found")
            } else {
                null
            }
        }

        val upstreamVersion = try {
            Version(tagName.removePrefix("v"))
        } catch (e: Exception) {
            LOG.d("Upstream update check: unrecognized tag: $tagName")
            return if (manual) {
                message("upstream.update.notification.failed", "unrecognized tag: $tagName")
            } else {
                null
            }
        }
        val localVersion = Version.current()

        // 只比较稳定三元组, 预发布段(SNAPSHOT/beta)一律忽略
        val upstreamStable = upstreamVersion.getStableVersion()
        val localStable = localVersion.getStableVersion()
        val hasNewerUpstream = Version(upstreamStable) > Version(localStable)
        if (!hasNewerUpstream) {
            return if (manual) {
                message("upstream.update.notification.upToDate", upstreamStable, localStable)
            } else {
                null
            }
        }

        val properties = PropertiesComponent.getInstance()
        val result = if (manual) {
            message("upstream.update.notification.message", upstreamStable, localStable, UPSTREAM_RELEASES_URL)
        } else {
            if (properties.getValue(NOTIFIED_VERSION_KEY) != upstreamStable) {
                showUpstreamUpdateNotification(upstreamStable, localStable)
            }
            null
        }
        properties.setValue(NOTIFIED_VERSION_KEY, upstreamStable)
        return result
    }

    /**
     * 从官方 Releases Atom 订阅源解析最新版本 tag.
     *
     * <p>不使用 GitHub REST API: 匿名调用限流 60 次/小时/IP, 走共享代理出口时极易 403;
     * Atom 源无此限制, 且无需解析 JSON/Gson 字段映射.
     *
     * @return 最新 Release 的 tag(如 "v3.9.5"), 解析失败返回 null
     */
    private fun fetchLatestTag(): String? {
        val atom = Http.get(UPSTREAM_RELEASES_ATOM_URL) { userAgent(Http.PLUGIN_USER_AGENT) }
        return RELEASE_ENTRY_TITLE_REGEX.find(atom)?.groupValues?.get(1)?.trim()
    }

    /**
     * 手动检测结果弹框: 版本不一致或已是最新均直接弹窗告知, 不依赖通知气泡.
     *
     * <p>检测在 IO 线程执行, MessageDialog 必须在 EDT 弹出;
     * 有 [onResult] 时由调用方指定父组件(设置面板按钮), 弹窗才会盖在设置对话框之上,
     * 否则无父组件弹窗会排在设置对话框后面, 关闭设置后才能看到.
     */
    private fun showResultDialog(content: String, onResult: ((String) -> Unit)? = null) {
        LOG.info("Upstream manual update check result: $content")
        // 必须用 ModalityState.any(): 从 IO 线程 invokeLater 默认是 NON_MODAL 模态,
        // 打开设置对话框期间会被延后到设置关闭才执行(表现为“点检测没反应, 关设置才弹框”)
        ApplicationManager.getApplication().invokeLater({
            if (onResult != null) {
                onResult(content)
            } else {
                Messages.showInfoMessage(null as Project?, content, message("upstream.update.notification.title"))
            }
        }, ModalityState.any())
    }

    /**
     * 弹出官方有新版本的提醒(自动周期检测使用).
     */
    private fun showUpstreamUpdateNotification(upstream: String, local: String) {
        val content = message(
            "upstream.update.notification.message",
            upstream,
            local,
            UPSTREAM_RELEASES_URL
        )
        val notification = NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP_ID)
            .createNotification(content, NotificationType.INFORMATION)
            .setTitle(message("upstream.update.notification.title"))
            .setIcon(TranslationIcons.Logo)
            .addAction(BrowseUpstreamReleasesAction())

        notifyAppLevel(notification)
    }

    /**
     * 应用级通知派发: 优先绑定第一个打开的项目以保证气泡能正常显示,
     * 无项目时仍可派发(仅留档通知面板).
     */
    private fun notifyAppLevel(notification: Notification) {
        val project = ProjectManager.getInstance().openProjects.firstOrNull()
        notification.notify(project)
    }

    private class BrowseUpstreamReleasesAction :
        AnAction(message("upstream.update.action.view.releases")) {

        override fun actionPerformed(e: AnActionEvent) {
            BrowserUtil.browse(UPSTREAM_RELEASES_URL)
        }
    }

    companion object {
        internal const val NOTIFICATION_GROUP_ID = "Translation Upstream Update"

        /** 首次检查延迟, 避开 IDE 启动高峰 */
        private const val INITIAL_DELAY_MILLIS = 30_000L

        private const val UPSTREAM_RELEASES_ATOM_URL =
            "https://github.com/YiiGuxing/TranslationPlugin/releases.atom"

        private val RELEASE_ENTRY_TITLE_REGEX = Regex("<entry>[\\s\\S]*?<title>([^<]+)</title>")

        private const val UPSTREAM_RELEASES_URL =
            "https://github.com/YiiGuxing/TranslationPlugin/releases"

        private const val NOTIFIED_VERSION_KEY = "${TranslationPlugin.STORAGE_ID}.upstream.version.notified"

        private val LOG = Logger.getInstance(UpstreamUpdateService::class.java)
    }
}
