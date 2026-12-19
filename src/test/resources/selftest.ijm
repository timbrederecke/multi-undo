// Runs the Multi Undo self test inside Fiji, writes the result to the file given as argument, quits.
out = getArgument();
if (out == "") out = getDirectory("temp") + "multiundo-selftest.txt";
s = "== Fiji " + getVersion() + "\n";
s = s + "== selftest\n" + call("multiundo.SelfTest.runAll") + "\n";
s = s + "== log\n" + getInfo("log");
File.saveString(s, out);
eval("script", "System.exit(0);");
