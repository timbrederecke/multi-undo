// Registers the Multi-Undo command listener at Fiji startup.
// Does nothing (no error) if the plugin jar was removed.
List.setCommands;
if (List.get("Start Multi Undo") != "") run("Start Multi Undo");
List.clear();
