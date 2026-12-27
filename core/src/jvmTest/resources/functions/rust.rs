use std::fmt;

pub struct Notebook {
    name: String,
    items: Vec<String>,
}

impl Notebook {
    pub fn new(name: &str) -> Self {
        Notebook { name: name.to_string(), items: Vec::new() }
    }

    pub(crate) async fn run(&mut self) {
        if self.items.is_empty() {
            return;
        }
        for item in &self.items {
            println!("{}", item);
        }
    }

    fn helper<T: Clone>(x: T) -> T {
        x.clone()
    }
}

impl fmt::Display for Notebook {
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        write!(f, "{}", self.name)
    }
}

pub enum Kind {
    A,
    B,
}

trait Listener {
    fn changed(&self, what: &str);
}

macro_rules! square {
    ($x:expr) => {
        $x * $x
    };
}

mod inner {
    pub unsafe extern "C" fn raw() {}
}

const LIMIT: u32 = 3;
