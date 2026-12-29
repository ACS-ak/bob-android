// Host test harness for serve.rs (Windows/Linux development).
// `serve-test.exe serve --port N --dir D` starts the server; set BOB_EXE to a real
// bob binary for the child eval/render/spec/inspect runs.
// On Android the real dispatch lives in main.rs (built by scripts/build_android.py).
mod serve;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() > 1 && args[1] == "serve" {
        serve::run(&args[2..]);
    } else {
        eprintln!("usage: serve-test serve [--port N] [--dir D]   (set BOB_EXE for child bob runs)");
        std::process::exit(2);
    }
}
