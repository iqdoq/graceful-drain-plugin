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
  var action = document.querySelector('meta[name="graceful-drain-action"]');
  if (action) {
    ["delay", "resume"].forEach(function (operation) {
      var label = action.getAttribute("data-" + operation);
      if (!label) return;
      var button = document.createElement("button");
      button.type = "button";
      button.className = "jenkins-button";
      button.textContent = label;
      button.addEventListener("click", function () {
        button.disabled = true;
        fetch(action.getAttribute("data-url"), {
            method: "POST",
            headers: crumb.wrap({}),
            body: new URLSearchParams({id: action.getAttribute("content"), operation: operation})
        }).then(function (response) {
          if (response.ok || response.status === 409) window.location.reload();
          else window.alert(response.statusText);
        }).catch(function (error) {
          window.alert(error.message);
        }).finally(function () {
          button.disabled = false;
        });
      });
      banner.appendChild(document.createTextNode(" "));
      banner.appendChild(button);
    });
  }
  panel.insertBefore(banner, panel.firstChild);
});
