package io.github.zhh_lgtm.nexo.ui.foundation

import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.*
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector

/** Only referenced symbols are materialized. All call sites share one immutable snapshot per style. */
object NexoIcons {
    val Accessibility by lazy { MiuixIcons.Symbol.Talkback.toImageVector(SymbolWeights.Medium) }
    val AccessibilityNew by lazy { MiuixIcons.Symbol.Talkback.toImageVector(SymbolWeights.Medium) }
    val AccountBalanceWallet by lazy { MiuixIcons.Symbol.Wallet.toImageVector(SymbolWeights.Medium) }
    val AccountTree by lazy { MiuixIcons.Symbol.MindMap.toImageVector(SymbolWeights.Medium) }
    val Add by lazy { MiuixIcons.Symbol.Add.toImageVector(SymbolWeights.Medium) }
    val AddTask by lazy { MiuixIcons.Symbol.Create.toImageVector(SymbolWeights.Medium) }
    val AdminPanelSettings by lazy { MiuixIcons.Symbol.PrivacySecurity.toImageVector(SymbolWeights.Medium) }
    val AdsClick by lazy { domainIcon("AdsClick", DomainPaths.AdsClick, mirror = false) }
    val AirplanemodeActive by lazy { domainIcon("AirplanemodeActive", DomainPaths.AirplanemodeActive, mirror = false) }
    val Alarm by lazy { MiuixIcons.Symbol.Alarm.toImageVector(SymbolWeights.Medium) }
    val AllInclusive by lazy { domainIcon("AllInclusive", DomainPaths.AllInclusive, mirror = false) }
    val Analytics by lazy { MiuixIcons.Symbol.DigitalStatistics.toImageVector(SymbolWeights.Medium) }
    val Android by lazy { domainIcon("Android", DomainPaths.Android, mirror = false) }
    val Api by lazy { domainIcon("Api", DomainPaths.Api, mirror = false) }
    val Apps by lazy { MiuixIcons.Symbol.GridView.toImageVector(SymbolWeights.Medium) }
    val Archive by lazy { domainIcon("Archive", DomainPaths.Archive, mirror = false) }
    val ArrowDownward by lazy { MiuixIcons.Symbol.ArrowDown.toImageVector(SymbolWeights.Medium) }
    val ArrowUpward by lazy { domainIcon("ArrowUpward", DomainPaths.ArrowUpward, mirror = false) }
    val Assistant by lazy { MiuixIcons.Symbol.Ai.toImageVector(SymbolWeights.Medium) }
    val AutoAwesome by lazy { MiuixIcons.Symbol.Ai.toImageVector(SymbolWeights.Medium) }
    val AutoFixHigh by lazy { MiuixIcons.Symbol.AiWriting.toImageVector(SymbolWeights.Medium) }
    val Backup by lazy { MiuixIcons.Symbol.Backup.toImageVector(SymbolWeights.Medium) }
    val BarChart by lazy { MiuixIcons.Symbol.DigitalStatistics.toImageVector(SymbolWeights.Medium) }
    val BatteryAlert by lazy { domainIcon("BatteryAlert", DomainPaths.BatteryAlert, mirror = false) }
    val BatteryChargingFull by lazy { MiuixIcons.Symbol.BatteryNew100Charging.toImageVector(SymbolWeights.Medium) }
    val Block by lazy { MiuixIcons.Symbol.Prohibit.toImageVector(SymbolWeights.Medium) }
    val Bluetooth by lazy { MiuixIcons.Symbol.Bluetooth.toImageVector(SymbolWeights.Medium) }
    val Bolt by lazy { domainIcon("Bolt", DomainPaths.Bolt, mirror = false) }
    val Bookmark by lazy { domainIcon("Bookmark", DomainPaths.Bookmark, mirror = false) }
    val BookmarkBorder by lazy { domainIcon("BookmarkBorder", DomainPaths.BookmarkBorder, mirror = false) }
    val Bookmarks by lazy { MiuixIcons.Symbol.Bookmarked.toImageVector(SymbolWeights.Medium) }
    val BrokenImage by lazy { domainIcon("BrokenImage", DomainPaths.BrokenImage, mirror = false) }
    val BugReport by lazy { domainIcon("BugReport", DomainPaths.BugReport, mirror = false) }
    val Build by lazy { MiuixIcons.Symbol.Repair1.toImageVector(SymbolWeights.Medium) }
    val BuildCircle by lazy { MiuixIcons.Symbol.Repair2.toImageVector(SymbolWeights.Medium) }
    val Cable by lazy { domainIcon("Cable", DomainPaths.Cable, mirror = false) }
    val Cached by lazy { MiuixIcons.Symbol.Cycle.toImageVector(SymbolWeights.Medium) }
    val CalendarMonth by lazy { MiuixIcons.Symbol.Date.toImageVector(SymbolWeights.Medium) }
    val Cancel by lazy { MiuixIcons.Symbol.CloseSetCircleBottom.toImageVector(SymbolWeights.Medium) }
    val CenterFocusStrong by lazy { MiuixIcons.Symbol.Scan.toImageVector(SymbolWeights.Medium) }
    val ChatBubble by lazy { domainIcon("ChatBubble", DomainPaths.ChatBubble, mirror = false) }
    val ChatBubbleOutline by lazy { domainIcon("ChatBubbleOutline", DomainPaths.ChatBubbleOutline, mirror = false) }
    val Check by lazy { MiuixIcons.Symbol.Ok.toImageVector(SymbolWeights.Medium) }
    val CheckBox by lazy { domainIcon("CheckBox", DomainPaths.CheckBox, mirror = false) }
    val CheckBoxOutlineBlank by lazy { domainIcon("CheckBoxOutlineBlank", DomainPaths.CheckBoxOutlineBlank, mirror = false) }
    val CheckCircle by lazy { domainIcon("CheckCircle", DomainPaths.CheckCircle, mirror = false) }
    val Checklist by lazy { MiuixIcons.Symbol.Tasks.toImageVector(SymbolWeights.Medium) }
    val ChevronLeft by lazy { MiuixIcons.Symbol.ChevronBackward.toImageVector(SymbolWeights.Medium) }
    val ChevronRight by lazy { MiuixIcons.Symbol.ChevronForward.toImageVector(SymbolWeights.Medium) }
    val Close by lazy { MiuixIcons.Symbol.Close1.toImageVector(SymbolWeights.Medium) }
    val Cloud by lazy { MiuixIcons.Symbol.CloudFill.toImageVector(SymbolWeights.Medium) }
    val CloudDownload by lazy { MiuixIcons.Symbol.Download.toImageVector(SymbolWeights.Medium) }
    val CloudOff by lazy { domainIcon("CloudOff", DomainPaths.CloudOff, mirror = false) }
    val CloudQueue by lazy { MiuixIcons.Symbol.CloudFill.toImageVector(SymbolWeights.Medium) }
    val Code by lazy { domainIcon("Code", DomainPaths.Code, mirror = false) }
    val Colorize by lazy { MiuixIcons.Symbol.Theme.toImageVector(SymbolWeights.Medium) }
    val CompareArrows by lazy { MiuixIcons.Symbol.Replace.toImageVector(SymbolWeights.Medium) }
    val Compress by lazy { MiuixIcons.Symbol.Compress.toImageVector(SymbolWeights.Medium) }
    val Computer by lazy { MiuixIcons.Symbol.Computer.toImageVector(SymbolWeights.Medium) }
    val Contacts by lazy { MiuixIcons.Symbol.Contacts.toImageVector(SymbolWeights.Medium) }
    val ContentCopy by lazy { MiuixIcons.Symbol.Copy.toImageVector(SymbolWeights.Medium) }
    val ContentPaste by lazy { MiuixIcons.Symbol.Paste.toImageVector(SymbolWeights.Medium) }
    val ContentPasteGo by lazy { domainIcon("ContentPasteGo", DomainPaths.ContentPasteGo, mirror = false) }
    val CreateNewFolder by lazy { MiuixIcons.Symbol.AddFolder.toImageVector(SymbolWeights.Medium) }
    val DarkMode by lazy { domainIcon("DarkMode", DomainPaths.DarkMode, mirror = false) }
    val Dashboard by lazy { MiuixIcons.Symbol.ControlCenter.toImageVector(SymbolWeights.Medium) }
    val DataUsage by lazy { MiuixIcons.Symbol.Data.toImageVector(SymbolWeights.Medium) }
    val Delete by lazy { domainIcon("Delete", DomainPaths.Delete, mirror = false) }
    val DeleteOutline by lazy { domainIcon("DeleteOutline", DomainPaths.DeleteOutline, mirror = false) }
    val DeleteSweep by lazy { MiuixIcons.Symbol.Delete.toImageVector(SymbolWeights.Medium) }
    val Description by lazy { MiuixIcons.Symbol.Document.toImageVector(SymbolWeights.Medium) }
    val Devices by lazy { MiuixIcons.Symbol.Device.toImageVector(SymbolWeights.Medium) }
    val Dns by lazy { domainIcon("Dns", DomainPaths.Dns, mirror = false) }
    val DocumentScanner by lazy { MiuixIcons.Symbol.Scan.toImageVector(SymbolWeights.Medium) }
    val Download by lazy { MiuixIcons.Symbol.Download.toImageVector(SymbolWeights.Medium) }
    val DragHandle by lazy { MiuixIcons.Symbol.DrawerListHandle.toImageVector(SymbolWeights.Medium) }
    val DriveFileMove by lazy { MiuixIcons.Symbol.MoveFile.toImageVector(SymbolWeights.Medium) }
    val Edit by lazy { MiuixIcons.Symbol.Edit.toImageVector(SymbolWeights.Medium) }
    val EditNote by lazy { MiuixIcons.Symbol.EditSubtitle.toImageVector(SymbolWeights.Medium) }
    val Engineering by lazy { MiuixIcons.Symbol.Maintenance.toImageVector(SymbolWeights.Medium) }
    val ErrorOutline by lazy { MiuixIcons.Symbol.Error1.toImageVector(SymbolWeights.Medium) }
    val Event by lazy { MiuixIcons.Symbol.Date.toImageVector(SymbolWeights.Medium) }
    val EventNote by lazy { MiuixIcons.Symbol.Schedule.toImageVector(SymbolWeights.Medium) }
    val ExpandLess by lazy { MiuixIcons.Symbol.ExpandLess.toImageVector(SymbolWeights.Medium) }
    val ExpandMore by lazy { MiuixIcons.Symbol.ExpandMore1.toImageVector(SymbolWeights.Medium) }
    val Explore by lazy { MiuixIcons.Symbol.Compass.toImageVector(SymbolWeights.Medium) }
    val Extension by lazy { domainIcon("Extension", DomainPaths.Extension, mirror = false) }
    val Face by lazy { MiuixIcons.Symbol.Face.toImageVector(SymbolWeights.Medium) }
    val FactCheck by lazy { MiuixIcons.Symbol.Tasks.toImageVector(SymbolWeights.Medium) }
    val Favorite by lazy { MiuixIcons.Symbol.FavoritesFill.toImageVector(SymbolWeights.Medium) }
    val Feedback by lazy { MiuixIcons.Symbol.Feedback1.toImageVector(SymbolWeights.Medium) }
    val FileDownload by lazy { MiuixIcons.Symbol.Download.toImageVector(SymbolWeights.Medium) }
    val FileOpen by lazy { MiuixIcons.Symbol.OpenWithOtherApp.toImageVector(SymbolWeights.Medium) }
    val FileUpload by lazy { MiuixIcons.Symbol.UploadCloud.toImageVector(SymbolWeights.Medium) }
    val FilterAlt by lazy { MiuixIcons.Symbol.Filter.toImageVector(SymbolWeights.Medium) }
    val FindInPage by lazy { MiuixIcons.Symbol.Search.toImageVector(SymbolWeights.Medium) }
    val FindReplace by lazy { MiuixIcons.Symbol.Replace.toImageVector(SymbolWeights.Medium) }
    val Flag by lazy { domainIcon("Flag", DomainPaths.Flag, mirror = false) }
    val Folder by lazy { MiuixIcons.Symbol.Folder.toImageVector(SymbolWeights.Medium) }
    val FolderOpen by lazy { domainIcon("FolderOpen", DomainPaths.FolderOpen, mirror = false) }
    val FolderShared by lazy { domainIcon("FolderShared", DomainPaths.FolderShared, mirror = false) }
    val FolderZip by lazy { MiuixIcons.Symbol.Compress.toImageVector(SymbolWeights.Medium) }
    val Forum by lazy { MiuixIcons.Symbol.Community.toImageVector(SymbolWeights.Medium) }
    val Forward10 by lazy { domainIcon("Forward10", DomainPaths.Forward10, mirror = false) }
    val Fullscreen by lazy { MiuixIcons.Symbol.FullScreen.toImageVector(SymbolWeights.Medium) }
    val FullscreenExit by lazy { MiuixIcons.Symbol.FitToScreen.toImageVector(SymbolWeights.Medium) }
    val GppGood by lazy { MiuixIcons.Symbol.SecurityStatus.toImageVector(SymbolWeights.Medium) }
    val GppMaybe by lazy { MiuixIcons.Symbol.SecurityEmergency.toImageVector(SymbolWeights.Medium) }
    val GraphicEq by lazy { MiuixIcons.Symbol.SoundWave.toImageVector(SymbolWeights.Medium) }
    val GridView by lazy { MiuixIcons.Symbol.GridView.toImageVector(SymbolWeights.Medium) }
    val Groups by lazy { MiuixIcons.Symbol.SharedMembers.toImageVector(SymbolWeights.Medium) }
    val Headset by lazy { MiuixIcons.Symbol.Earphones.toImageVector(SymbolWeights.Medium) }
    val Hearing by lazy { MiuixIcons.Symbol.HearingAid.toImageVector(SymbolWeights.Medium) }
    val History by lazy { MiuixIcons.Symbol.Recent.toImageVector(SymbolWeights.Medium) }
    val Home by lazy { MiuixIcons.Symbol.HomeScreen.toImageVector(SymbolWeights.Medium) }
    val HourglassEmpty by lazy { domainIcon("HourglassEmpty", DomainPaths.HourglassEmpty, mirror = false) }
    val HourglassTop by lazy { domainIcon("HourglassTop", DomainPaths.HourglassTop, mirror = false) }
    val Hub by lazy { MiuixIcons.Symbol.MoreConnections.toImageVector(SymbolWeights.Medium) }
    val Image by lazy { MiuixIcons.Symbol.Image.toImageVector(SymbolWeights.Medium) }
    val Inbox by lazy { domainIcon("Inbox", DomainPaths.Inbox, mirror = false) }
    val Info by lazy { MiuixIcons.Symbol.Info.toImageVector(SymbolWeights.Medium) }
    val InsertDriveFile by lazy { MiuixIcons.Symbol.File.toImageVector(SymbolWeights.Medium) }
    val Insights by lazy { MiuixIcons.Symbol.DigitalStatistics.toImageVector(SymbolWeights.Medium) }
    val Inventory by lazy { domainIcon("Inventory", DomainPaths.Inventory, mirror = false) }
    val Inventory2 by lazy { domainIcon("Inventory2", DomainPaths.Inventory2, mirror = false) }
    val IosShare by lazy { MiuixIcons.Symbol.Share.toImageVector(SymbolWeights.Medium) }
    val Key by lazy { MiuixIcons.Symbol.Key.toImageVector(SymbolWeights.Medium) }
    val Keyboard by lazy { MiuixIcons.Symbol.Keyboard.toImageVector(SymbolWeights.Medium) }
    val KeyboardArrowDown by lazy { MiuixIcons.Symbol.ExpandMore1.toImageVector(SymbolWeights.Medium) }
    val KeyboardArrowRight by lazy { MiuixIcons.Symbol.ChevronForward.toImageVector(SymbolWeights.Medium) }
    val KeyboardArrowUp by lazy { MiuixIcons.Symbol.ExpandLess.toImageVector(SymbolWeights.Medium) }
    val KeyboardCommandKey by lazy { domainIcon("KeyboardCommandKey", DomainPaths.KeyboardCommandKey, mirror = false) }
    val KeyboardHide by lazy { domainIcon("KeyboardHide", DomainPaths.KeyboardHide, mirror = false) }
    val Language by lazy { MiuixIcons.Symbol.WorldClock.toImageVector(SymbolWeights.Medium) }
    val Layers by lazy { MiuixIcons.Symbol.Layers.toImageVector(SymbolWeights.Medium) }
    val LibraryAdd by lazy { MiuixIcons.Symbol.AddCircle.toImageVector(SymbolWeights.Medium) }
    val LibraryBooks by lazy { MiuixIcons.Symbol.Book.toImageVector(SymbolWeights.Medium) }
    val LightMode by lazy { MiuixIcons.Symbol.DisplayBrightness.toImageVector(SymbolWeights.Medium) }
    val Lightbulb by lazy { domainIcon("Lightbulb", DomainPaths.Lightbulb, mirror = false) }
    val Link by lazy { MiuixIcons.Symbol.Link.toImageVector(SymbolWeights.Medium) }
    val LinkOff by lazy { domainIcon("LinkOff", DomainPaths.LinkOff, mirror = false) }
    val LocationOn by lazy { MiuixIcons.Symbol.Location.toImageVector(SymbolWeights.Medium) }
    val Lock by lazy { MiuixIcons.Symbol.Lock.toImageVector(SymbolWeights.Medium) }
    val LockOpen by lazy { MiuixIcons.Symbol.Unlock.toImageVector(SymbolWeights.Medium) }
    val Mail by lazy { MiuixIcons.Symbol.Email.toImageVector(SymbolWeights.Medium) }
    val ManageSearch by lazy { MiuixIcons.Symbol.Search.toImageVector(SymbolWeights.Medium) }
    val Map by lazy { domainIcon("Map", DomainPaths.Map, mirror = false) }
    val Memory by lazy { domainIcon("Memory", DomainPaths.Memory, mirror = false) }
    val Mic by lazy { MiuixIcons.Symbol.Mic.toImageVector(SymbolWeights.Medium) }
    val MicOff by lazy { MiuixIcons.Symbol.MicSlash.toImageVector(SymbolWeights.Medium) }
    val MirroredArrowBack by lazy { domainIcon("MirroredArrowBack", DomainPaths.MirroredArrowBack, mirror = true) }
    val MirroredArrowForward by lazy { domainIcon("MirroredArrowForward", DomainPaths.MirroredArrowForward, mirror = true) }
    val MirroredArticle by lazy { domainIcon("MirroredArticle", DomainPaths.MirroredArticle, mirror = true) }
    val MirroredBackspace by lazy { domainIcon("MirroredBackspace", DomainPaths.MirroredBackspace, mirror = true) }
    val MirroredCallSplit by lazy { domainIcon("MirroredCallSplit", DomainPaths.MirroredCallSplit, mirror = true) }
    val MirroredChat by lazy { domainIcon("MirroredChat", DomainPaths.MirroredChat, mirror = true) }
    val MirroredFactCheck by lazy { domainIcon("MirroredFactCheck", DomainPaths.MirroredFactCheck, mirror = true) }
    val MirroredInsertDriveFile by lazy { domainIcon("MirroredInsertDriveFile", DomainPaths.MirroredInsertDriveFile, mirror = true) }
    val MirroredKeyboardArrowRight by lazy { domainIcon("MirroredKeyboardArrowRight", DomainPaths.MirroredKeyboardArrowRight, mirror = true) }
    val MirroredKeyboardReturn by lazy { domainIcon("MirroredKeyboardReturn", DomainPaths.MirroredKeyboardReturn, mirror = true) }
    val MirroredLogout by lazy { domainIcon("MirroredLogout", DomainPaths.MirroredLogout, mirror = true) }
    val MirroredManageSearch by lazy { domainIcon("MirroredManageSearch", DomainPaths.MirroredManageSearch, mirror = true) }
    val MirroredMenuBook by lazy { domainIcon("MirroredMenuBook", DomainPaths.MirroredMenuBook, mirror = true) }
    val MirroredNotes by lazy { domainIcon("MirroredNotes", DomainPaths.MirroredNotes, mirror = true) }
    val MirroredOpenInNew by lazy { domainIcon("MirroredOpenInNew", DomainPaths.MirroredOpenInNew, mirror = true) }
    val MirroredOutlineShortText by lazy { domainIcon("MirroredOutlineShortText", DomainPaths.MirroredOutlineShortText, mirror = true) }
    val MirroredReceiptLong by lazy { domainIcon("MirroredReceiptLong", DomainPaths.MirroredReceiptLong, mirror = true) }
    val MirroredSend by lazy { domainIcon("MirroredSend", DomainPaths.MirroredSend, mirror = true) }
    val MirroredStickyNote2 by lazy { domainIcon("MirroredStickyNote2", DomainPaths.MirroredStickyNote2, mirror = true) }
    val MirroredUndo by lazy { domainIcon("MirroredUndo", DomainPaths.MirroredUndo, mirror = true) }
    val MirroredVolumeOff by lazy { domainIcon("MirroredVolumeOff", DomainPaths.MirroredVolumeOff, mirror = true) }
    val MirroredVolumeUp by lazy { domainIcon("MirroredVolumeUp", DomainPaths.MirroredVolumeUp, mirror = true) }
    val MonitorHeart by lazy { MiuixIcons.Symbol.Activity.toImageVector(SymbolWeights.Medium) }
    val MoreHoriz by lazy { MiuixIcons.Symbol.More.toImageVector(SymbolWeights.Medium) }
    val MoreVert by lazy { domainIcon("MoreVert", DomainPaths.MoreVert, mirror = false) }
    val MusicNote by lazy { MiuixIcons.Symbol.Music1.toImageVector(SymbolWeights.Medium) }
    val MyLocation by lazy { MiuixIcons.Symbol.Location.toImageVector(SymbolWeights.Medium) }
    val Notifications by lazy { MiuixIcons.Symbol.Notifications.toImageVector(SymbolWeights.Medium) }
    val NotificationsActive by lazy { MiuixIcons.Symbol.NotificationReminders.toImageVector(SymbolWeights.Medium) }
    val OpenInBrowser by lazy { MiuixIcons.Symbol.HtmlViewer.toImageVector(SymbolWeights.Medium) }
    val OpenInNew by lazy { MiuixIcons.Symbol.OpenWithOtherApp.toImageVector(SymbolWeights.Medium) }
    val OpenWith by lazy { domainIcon("OpenWith", DomainPaths.OpenWith, mirror = false) }
    val OutlineAdd by lazy { MiuixIcons.Symbol.Add.toImageVector(SymbolWeights.Light) }
    val OutlineArchive by lazy { domainIcon("OutlineArchive", DomainPaths.OutlineArchive, mirror = false) }
    val OutlineCreateNewFolder by lazy { MiuixIcons.Symbol.AddFolder.toImageVector(SymbolWeights.Light) }
    val OutlineDelete by lazy { MiuixIcons.Symbol.Delete.toImageVector(SymbolWeights.Light) }
    val OutlineDownload by lazy { MiuixIcons.Symbol.Download.toImageVector(SymbolWeights.Light) }
    val OutlineEdit by lazy { MiuixIcons.Symbol.Edit.toImageVector(SymbolWeights.Light) }
    val OutlineFolder by lazy { MiuixIcons.Symbol.Folder.toImageVector(SymbolWeights.Light) }
    val OutlineKeyboardArrowDown by lazy { MiuixIcons.Symbol.ExpandMore1.toImageVector(SymbolWeights.Light) }
    val OutlineMoreHoriz by lazy { MiuixIcons.Symbol.More.toImageVector(SymbolWeights.Light) }
    val OutlinePushPin by lazy { MiuixIcons.Symbol.Pin.toImageVector(SymbolWeights.Light) }
    val OutlineRefresh by lazy { MiuixIcons.Symbol.Refresh.toImageVector(SymbolWeights.Light) }
    val OutlineSettings by lazy { MiuixIcons.Symbol.Settings.toImageVector(SymbolWeights.Light) }
    val Palette by lazy { MiuixIcons.Symbol.Theme.toImageVector(SymbolWeights.Medium) }
    val PanTool by lazy { domainIcon("PanTool", DomainPaths.PanTool, mirror = false) }
    val Password by lazy { MiuixIcons.Symbol.Key.toImageVector(SymbolWeights.Medium) }
    val Pause by lazy { MiuixIcons.Symbol.Pause.toImageVector(SymbolWeights.Medium) }
    val PauseCircle by lazy { MiuixIcons.Symbol.Pause.toImageVector(SymbolWeights.Medium) }
    val PauseCircleOutline by lazy { MiuixIcons.Symbol.Pause.toImageVector(SymbolWeights.Medium) }
    val Payments by lazy { MiuixIcons.Symbol.BankCard.toImageVector(SymbolWeights.Medium) }
    val PendingActions by lazy { MiuixIcons.Symbol.ScheduleManagement.toImageVector(SymbolWeights.Medium) }
    val Person by lazy { MiuixIcons.Symbol.Profile.toImageVector(SymbolWeights.Medium) }
    val PersonOutline by lazy { MiuixIcons.Symbol.Profile.toImageVector(SymbolWeights.Medium) }
    val Pets by lazy { MiuixIcons.Symbol.Pet.toImageVector(SymbolWeights.Medium) }
    val Phone by lazy { MiuixIcons.Symbol.Phone.toImageVector(SymbolWeights.Medium) }
    val PhoneAndroid by lazy { MiuixIcons.Symbol.Phone.toImageVector(SymbolWeights.Medium) }
    val PhotoCamera by lazy { MiuixIcons.Symbol.Camera1.toImageVector(SymbolWeights.Medium) }
    val PictureInPictureAlt by lazy { MiuixIcons.Symbol.SmallWindow.toImageVector(SymbolWeights.Medium) }
    val PlayArrow by lazy { MiuixIcons.Symbol.Play.toImageVector(SymbolWeights.Medium) }
    val PlayCircle by lazy { MiuixIcons.Symbol.Play.toImageVector(SymbolWeights.Medium) }
    val PowerSettingsNew by lazy { MiuixIcons.Symbol.Power.toImageVector(SymbolWeights.Medium) }
    val Psychology by lazy { MiuixIcons.Symbol.Ai.toImageVector(SymbolWeights.Medium) }
    val Public by lazy { domainIcon("Public", DomainPaths.Public, mirror = false) }
    val PushPin by lazy { MiuixIcons.Symbol.Pin.toImageVector(SymbolWeights.Medium) }
    val QrCodeScanner by lazy { MiuixIcons.Symbol.Scan.toImageVector(SymbolWeights.Medium) }
    val QuestionAnswer by lazy { MiuixIcons.Symbol.Messages.toImageVector(SymbolWeights.Medium) }
    val RadioButtonUnchecked by lazy { domainIcon("RadioButtonUnchecked", DomainPaths.RadioButtonUnchecked, mirror = false) }
    val ReceiptLong by lazy { domainIcon("ReceiptLong", DomainPaths.ReceiptLong, mirror = false) }
    val RecordVoiceOver by lazy { MiuixIcons.Symbol.Recording.toImageVector(SymbolWeights.Medium) }
    val Refresh by lazy { MiuixIcons.Symbol.Refresh.toImageVector(SymbolWeights.Medium) }
    val Remove by lazy { MiuixIcons.Symbol.Remove1.toImageVector(SymbolWeights.Medium) }
    val Replay by lazy { MiuixIcons.Symbol.Reset.toImageVector(SymbolWeights.Medium) }
    val Replay10 by lazy { domainIcon("Replay10", DomainPaths.Replay10, mirror = false) }
    val Report by lazy { MiuixIcons.Symbol.Report.toImageVector(SymbolWeights.Medium) }
    val RestartAlt by lazy { MiuixIcons.Symbol.Reset.toImageVector(SymbolWeights.Medium) }
    val Restore by lazy { MiuixIcons.Symbol.BackupData.toImageVector(SymbolWeights.Medium) }
    val Router by lazy { MiuixIcons.Symbol.Router.toImageVector(SymbolWeights.Medium) }
    val Savings by lazy { MiuixIcons.Symbol.Wallet.toImageVector(SymbolWeights.Medium) }
    val Schedule by lazy { MiuixIcons.Symbol.Schedule.toImageVector(SymbolWeights.Medium) }
    val School by lazy { MiuixIcons.Symbol.EducationTraining.toImageVector(SymbolWeights.Medium) }
    val Science by lazy { domainIcon("Science", DomainPaths.Science, mirror = false) }
    val ScreenshotMonitor by lazy { MiuixIcons.Symbol.ScreenCapture.toImageVector(SymbolWeights.Medium) }
    val Search by lazy { MiuixIcons.Symbol.Search.toImageVector(SymbolWeights.Medium) }
    val SearchOff by lazy { domainIcon("SearchOff", DomainPaths.SearchOff, mirror = false) }
    val Security by lazy { MiuixIcons.Symbol.Security1.toImageVector(SymbolWeights.Medium) }
    val Settings by lazy { MiuixIcons.Symbol.Settings.toImageVector(SymbolWeights.Medium) }
    val SettingsVoice by lazy { MiuixIcons.Symbol.Microphone.toImageVector(SymbolWeights.Medium) }
    val Share by lazy { MiuixIcons.Symbol.Share.toImageVector(SymbolWeights.Medium) }
    val Shield by lazy { MiuixIcons.Symbol.Security2.toImageVector(SymbolWeights.Medium) }
    val ShoppingBag by lazy { MiuixIcons.Symbol.Store.toImageVector(SymbolWeights.Medium) }
    val SmartToy by lazy { MiuixIcons.Symbol.Ai.toImageVector(SymbolWeights.Medium) }
    val Smartphone by lazy { MiuixIcons.Symbol.Phone.toImageVector(SymbolWeights.Medium) }
    val Sort by lazy { MiuixIcons.Symbol.Sort1.toImageVector(SymbolWeights.Medium) }
    val Source by lazy { MiuixIcons.Symbol.Folder.toImageVector(SymbolWeights.Medium) }
    val Speed by lazy { MiuixIcons.Symbol.PlaybackSpeed.toImageVector(SymbolWeights.Medium) }
    val Star by lazy { MiuixIcons.Symbol.Starred.toImageVector(SymbolWeights.Medium) }
    val StarOutline by lazy { MiuixIcons.Symbol.Favorites.toImageVector(SymbolWeights.Medium) }
    val Stop by lazy { domainIcon("Stop", DomainPaths.Stop, mirror = false) }
    val Storage by lazy { domainIcon("Storage", DomainPaths.Storage, mirror = false) }
    val Stream by lazy { MiuixIcons.Symbol.SoundWave.toImageVector(SymbolWeights.Medium) }
    val SupportAgent by lazy { MiuixIcons.Symbol.Help.toImageVector(SymbolWeights.Medium) }
    val SwapHoriz by lazy { MiuixIcons.Symbol.Replace.toImageVector(SymbolWeights.Medium) }
    val SwapVert by lazy { domainIcon("SwapVert", DomainPaths.SwapVert, mirror = false) }
    val SwipeUp by lazy { domainIcon("SwipeUp", DomainPaths.SwipeUp, mirror = false) }
    val Sync by lazy { MiuixIcons.Symbol.AccountsSync.toImageVector(SymbolWeights.Medium) }
    val SystemUpdate by lazy { MiuixIcons.Symbol.SystemUpdate.toImageVector(SymbolWeights.Medium) }
    val TableChart by lazy { MiuixIcons.Symbol.Data.toImageVector(SymbolWeights.Medium) }
    val Terminal by lazy { domainIcon("Terminal", DomainPaths.Terminal, mirror = false) }
    val TextFields by lazy { MiuixIcons.Symbol.EditSubtitle.toImageVector(SymbolWeights.Medium) }
    val Timer by lazy { MiuixIcons.Symbol.Timer.toImageVector(SymbolWeights.Medium) }
    val TouchApp by lazy { domainIcon("TouchApp", DomainPaths.TouchApp, mirror = false) }
    val Translate by lazy { MiuixIcons.Symbol.Translate.toImageVector(SymbolWeights.Medium) }
    val TravelExplore by lazy { MiuixIcons.Symbol.Compass.toImageVector(SymbolWeights.Medium) }
    val Tune by lazy { MiuixIcons.Symbol.Tune.toImageVector(SymbolWeights.Medium) }
    val UnfoldLess by lazy { MiuixIcons.Symbol.CollapseList.toImageVector(SymbolWeights.Medium) }
    val UnfoldMore by lazy { MiuixIcons.Symbol.ExpandList.toImageVector(SymbolWeights.Medium) }
    val Upload by lazy { MiuixIcons.Symbol.UploadCloud.toImageVector(SymbolWeights.Medium) }
    val UploadFile by lazy { MiuixIcons.Symbol.UploadCloud.toImageVector(SymbolWeights.Medium) }
    val VerifiedUser by lazy { MiuixIcons.Symbol.SecurityStatus.toImageVector(SymbolWeights.Medium) }
    val Vibration by lazy { MiuixIcons.Symbol.SoundVibration.toImageVector(SymbolWeights.Medium) }
    val Videocam by lazy { MiuixIcons.Symbol.Video.toImageVector(SymbolWeights.Medium) }
    val ViewAgenda by lazy { MiuixIcons.Symbol.ListView.toImageVector(SymbolWeights.Medium) }
    val ViewInAr by lazy { domainIcon("ViewInAr", DomainPaths.ViewInAr, mirror = false) }
    val Visibility by lazy { MiuixIcons.Symbol.Show.toImageVector(SymbolWeights.Medium) }
    val VisibilityOff by lazy { MiuixIcons.Symbol.Hide.toImageVector(SymbolWeights.Medium) }
    val VolumeOff by lazy { MiuixIcons.Symbol.VolumeOff.toImageVector(SymbolWeights.Medium) }
    val VolumeUp by lazy { MiuixIcons.Symbol.VolumeUp.toImageVector(SymbolWeights.Medium) }
    val VpnKey by lazy { MiuixIcons.Symbol.Key.toImageVector(SymbolWeights.Medium) }
    val Warning by lazy { domainIcon("Warning", DomainPaths.Warning, mirror = false) }
    val WarningAmber by lazy { domainIcon("WarningAmber", DomainPaths.WarningAmber, mirror = false) }
    val WebAsset by lazy { MiuixIcons.Symbol.HtmlViewer.toImageVector(SymbolWeights.Medium) }
    val Webhook by lazy { domainIcon("Webhook", DomainPaths.Webhook, mirror = false) }
    val Wifi by lazy { MiuixIcons.Symbol.Wlan.toImageVector(SymbolWeights.Medium) }
    val ZoomIn by lazy { domainIcon("ZoomIn", DomainPaths.ZoomIn, mirror = false) }
    val ZoomOut by lazy { MiuixIcons.Symbol.ZoomOut.toImageVector(SymbolWeights.Medium) }
}
