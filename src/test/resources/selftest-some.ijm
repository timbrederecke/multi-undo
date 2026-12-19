// Runs single self tests inside Fiji. Argument: "<result file>|testA,testB", e.g. "/tmp/r.txt|testStack".
arg = getArgument();
i = indexOf(arg, "|");
out = substring(arg, 0, i);
names = substring(arg, i + 1);
s = "== selftest\n" + call("multiundo.SelfTest.runSome", names) + "\n";
s = s + "== log\n" + getInfo("log");
File.saveString(s, out);
eval("script", "System.exit(0);");
