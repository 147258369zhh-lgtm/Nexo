package io.github.mangi.nexo.fork.tasks

internal val ProactiveScreenshotWatcher = ScreenshotProposalObserver { ProactiveProposalRepository.forContext(it) }
