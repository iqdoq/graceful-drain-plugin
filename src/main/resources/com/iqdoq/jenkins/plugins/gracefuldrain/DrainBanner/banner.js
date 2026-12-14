// Shows the graceful-drain announcement: in place of the plugin's own quiet-down reason, or as a
// banner of its own during a drain, when Jenkins shows none. Text only, never markup.
document.addEventListener("DOMContentLoaded", function () {
  var meta = document.querySelector('meta[name="graceful-drain-message"]');
  var panel = document.getElementById("main-panel");
  if (!meta || !panel) {
    return;
  }
  var text = meta.getAttribute("content");
  var core = document.getElementById("shutdown-msg");
  if (core) {
    if (core.textContent.trim() === meta.getAttribute("data-reason")) {
      core.textContent = text;
    }
    return;
  }
  var banner = document.createElement("div");
  banner.id = "shutdown-msg";
  banner.className = "graceful-drain-msg";
  banner.textContent = text;
  panel.insertBefore(banner, panel.firstChild);
});
