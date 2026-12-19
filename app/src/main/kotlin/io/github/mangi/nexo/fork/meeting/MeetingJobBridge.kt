package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.fork.jobs.jobKernelForContext

internal object MeetingJobBridge : MeetingJobs({ jobKernelForContext(it) })
