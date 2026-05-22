package kolt.publish

import kolt.config.PublishingMode
import kolt.infra.eprintln

interface PublishProgressSink {
  fun onDeploymentSubmitted(deploymentId: String, mode: PublishingMode)

  fun onPollTick(state: DeploymentState, elapsedSeconds: Long)

  companion object {
    val NoOp: PublishProgressSink =
      object : PublishProgressSink {
        override fun onDeploymentSubmitted(deploymentId: String, mode: PublishingMode) {}

        override fun onPollTick(state: DeploymentState, elapsedSeconds: Long) {}
      }
  }
}

class StderrPublishProgressSink(private val emit: (String) -> Unit = ::eprintln) :
  PublishProgressSink {
  override fun onDeploymentSubmitted(deploymentId: String, mode: PublishingMode) {
    emit("deployment submitted: $deploymentId")
    emit("validation and publishing may take a while.")
    emit(
      "interrupting kolt does not undo the deployment; the Portal keeps processing it. " +
        "you can check or publish it later by its id ($deploymentId)."
    )
  }

  override fun onPollTick(state: DeploymentState, elapsedSeconds: Long) {
    emit("${state.name.lowercase()}... (${formatElapsed(elapsedSeconds)})")
  }
}

private fun formatElapsed(elapsedSeconds: Long): String {
  val minutes = elapsedSeconds / 60
  val seconds = elapsedSeconds % 60
  return "$minutes:${seconds.toString().padStart(2, '0')}"
}
